package kairo.vistrel.streaming.http;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 轻量嵌入式 Netty HTTP/WS 服务宿主：端口监听、每连接 handler 链装配与线程组生命周期收尾
 */
public final class EmbeddedHttpServer {
    private final Supplier<ChannelHandler[]> handlerFactory;
    private final Runnable beforeShutdown;
    private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile boolean running = false;

    /**
     * @param handlerFactory 每条连接调用一次，返回该连接专属的 Netty handler 链
     * @param beforeShutdown 关入口时先于关闭连接执行的回调，供会话层发优雅关闭帧
     */
    public EmbeddedHttpServer(Supplier<ChannelHandler[]> handlerFactory, Runnable beforeShutdown) {
        this.handlerFactory = Objects.requireNonNull(handlerFactory, "handlerFactory");
        this.beforeShutdown = Objects.requireNonNull(beforeShutdown, "beforeShutdown");
    }

    /**
     * 启动监听服务（幂等：已运行时直接返回）
     *
     * @param bindAddress 绑定地址（主机名或 IP 字面量）；解析不出时直接报错，不静默回退
     * @param port        监听端口
     * @throws IOException bindAddress 无法解析时抛出
     */
    public synchronized void start(String bindAddress, int port) throws Exception {
        if (running) {
            return;
        }
        // 主机名走本机 DNS 解析：解析不出或解析出的地址不归属本机时由 bind 直接报错，不静默回退
        InetAddress bindTo;
        try {
            bindTo = InetAddress.getByName(bindAddress);
        } catch (UnknownHostException e) {
            throw new IOException("配置项 bindAddress 无法解析: " + bindAddress, e);
        }
        bossGroup = new NioEventLoopGroup(1);
        // 同步 SDP 协商占住一个 worker，留出余量处理其它连接
        workerGroup = new NioEventLoopGroup(4);
        try {
            ServerBootstrap b = new ServerBootstrap();
            b
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        channels.add(ch);
                        ch.pipeline().addLast(handlerFactory.get());
                    }
                });

            serverChannel = b.bind(new InetSocketAddress(bindTo, port)).sync().channel();
            running = true;
        } catch (Throwable t) {
            stop();
            throw t;
        }
    }

    /**
     * 实际监听端口：传入 0 时由系统分配空闲端口，调用方靠此取回真实端口
     *
     * @return 实际监听端口；未监听时返回 {@code -1}
     */
    public int boundPort() {
        Channel channel = serverChannel;
        return channel != null ? ((InetSocketAddress) channel.localAddress()).getPort() : -1;
    }

    /**
     * 停止接客：关闭监听端口与全部已接入连接，Netty 线程组保持存活供 {@link #stop()} 收尾；幂等
     */
    public synchronized void stopAccepting() {
        if (serverChannel == null) {
            return;
        }
        beforeShutdown.run();
        // 有界等待端口与连接释放：紧随的重启才能确定性 bind 成功
        channels.close().awaitUninterruptibly(1, TimeUnit.SECONDS);
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly(1, TimeUnit.SECONDS);
            serverChannel = null;
        }
    }

    /**
     * 完整停机：先停止接客，再依序关闭 boss / worker 线程组；未监听且无线程组时直接返回，幂等
     */
    public synchronized void stop() {
        if (!running && bossGroup == null && workerGroup == null) {
            return;
        }
        stopAccepting();
        running = false;
        if (bossGroup != null) {
            shutdownGroup(bossGroup);
            bossGroup = null;
        }
        if (workerGroup != null) {
            shutdownGroup(workerGroup);
            workerGroup = null;
        }
    }

    public boolean isRunning() {
        return running;
    }

    private static void shutdownGroup(EventLoopGroup group) {
        // quietPeriod=0：无在途任务即完成，不引入默认 2s 安静期；await 兜底防悬挂
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
    }
}
