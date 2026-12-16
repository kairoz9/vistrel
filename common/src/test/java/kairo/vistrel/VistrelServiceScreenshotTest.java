package kairo.vistrel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import kairo.vistrel.config.VistrelConfig;
import kairo.vistrel.streaming.ClientEvent;
import kairo.vistrel.streaming.DownloadTicketGate;
import kairo.vistrel.streaming.DownloadRegistry;
import kairo.vistrel.streaming.FakeSessionServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 截图透传门面测试：串流状态门控与事件下发 (0 JNI, 0 端口占用)
 */
public class VistrelServiceScreenshotTest {
    @TempDir
    Path tempDir;
    private FakeSessionServer fakeServer;
    private DownloadRegistry downloads;

    @BeforeEach
    void startService() {
        FakeSessionServer.Factory factory = new FakeSessionServer.Factory();
        downloads = new DownloadRegistry();
        VistrelService.start(
                () -> new VistrelConfig(30808, "testPassword123", 128, false, true),
                factory,
                new FakeSessionServer.FakeEncoderChannel(),
                new FakeSessionServer.FakeEncoderChannel(),
                downloads
        );
        fakeServer = factory.latest();
    }

    @AfterEach
    void stopService() {
        VistrelService.stop();
    }

    private Path screenshotFile(String name) throws Exception {
        Path file = Files.createDirectories(tempDir.resolve("screenshots")).resolve(name);
        Files.write(file, new byte[] {1, 2, 3});
        return file.toAbsolutePath().normalize();
    }

    @Test
    void testNoPublishWhenNotStreaming() throws Exception {
        Path file = screenshotFile("shot.png");
        downloads.activateSession("test-session");

        Assertions.assertFalse(VistrelService.isStreaming(), "前置条件：无远程会话");
        VistrelService.onScreenshotWritten(file, "vistrel-shot.png");
        Assertions.assertTrue(fakeServer.getEvents().isEmpty(), "未串流时不得签发链接或推送截图事件");
    }

    @Test
    void testPublishesScreenshotEventWhenStreaming() throws Exception {
        fakeServer.simulateClientConnected(1280, 720, 60);
        downloads.activateSession("test-session");

        Path valid = screenshotFile("2026-12-16_12.34.56.png");
        VistrelService.onScreenshotWritten(valid, "vistrel-2026-12-16_12.34.56.png");
        List<ClientEvent> events = fakeServer.getEvents();
        Assertions.assertEquals(1, events.size(), "串流截图必须推送 screenshot 事件");
        ClientEvent.Screenshot event = Assertions.assertInstanceOf(ClientEvent.Screenshot.class, events.get(0));
        Assertions.assertEquals("vistrel-2026-12-16_12.34.56.png", event.name(), "下载名必须带 vistrel- 前缀");
        Assertions.assertTrue(
                event.url().startsWith(DownloadTicketGate.PATH_PREFIX),
                "事件 URL 必须是同源相对下载路径: " + event.url()
        );
        String token = event.url().substring(DownloadTicketGate.PATH_PREFIX.length());
        DownloadTicketGate.Entry claimed = downloads.claim(token, "test-session");
        Assertions.assertNotNull(claimed, "推送的事件链接必须对应已注册的一次性条目");
        Assertions.assertEquals(valid, claimed.path(), "注册条目必须指向该截图文件");
        Assertions.assertEquals("image/png", claimed.contentType(), "截图下载 Content-Type 必须为 image/png");
    }

    @Test
    void testSilentAfterClientDisconnected() throws Exception {
        fakeServer.simulateClientConnected(1280, 720, 60);
        downloads.activateSession("test-session");
        fakeServer.simulateClientDisconnected();
        downloads.closeSession("test-session");

        Path file = screenshotFile("shot.png");
        VistrelService.onScreenshotWritten(file, "vistrel-shot.png");
        Assertions.assertTrue(fakeServer.getEvents().isEmpty(), "会话断开后不得推送截图事件");
    }
}
