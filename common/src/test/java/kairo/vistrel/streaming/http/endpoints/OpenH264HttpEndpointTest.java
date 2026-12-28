package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.natives.OpenH264Loader;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * OpenH264 管理端点的令牌鉴权、状态查询与安装结果映射
 */
class OpenH264HttpEndpointTest {
    private static final byte[] BODY = {1, 2, 3, 4};

    private static final class FakeLibrary implements OpenH264HttpEndpoint.Library {
        OpenH264Loader.Status status;
        OpenH264Loader.InstallResult installResult;
        byte[] installedBytes;
        int statusCalls;
        int installCalls;

        @Override
        public OpenH264Loader.Status status() {
            statusCalls++;
            return status;
        }

        @Override
        public OpenH264Loader.InstallResult install(byte[] data) {
            installCalls++;
            installedBytes = data;
            return installResult;
        }
    }

    private static OpenH264Loader.Status status(boolean installed, boolean loaded) {
        return new OpenH264Loader.Status(
                installed,
                loaded,
                true,
                "linux",
                "libopenh264-2.6.0-linux64.8.so.bz2",
                "https://ciscobinary.openh264.org/libopenh264-2.6.0-linux64.8.so.bz2"
        );
    }

    private static HttpRoute route(OpenH264HttpEndpoint endpoint, String method, String path) {
        return endpoint
            .routes()
            .stream()
            .filter(r -> r.method().equals(method) && r.path().equals(path))
            .findFirst()
            .orElseThrow()
            .with(new AuthMiddleware());
    }

    private static HttpRequest request(String method, String path, String auth, byte[] body) {
        Map<String, String> headers = auth == null ? Map.of() : Map.of("authorization", auth);
        Object activeSession = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                ? AccessTokens.verify(auth.substring(7).trim())
                : null;
        return new HttpRequest(method, path, headers, body, activeSession);
    }

    private static HttpResponse respond(HttpRoute route, HttpRequest request) {
        return route.handle(request).toCompletableFuture().join();
    }

    private static JsonObject json(HttpResponse response) {
        Assertions.assertInstanceOf(HttpResponse.Bytes.class, response);
        HttpResponse.Bytes bytes = (HttpResponse.Bytes) response;
        Assertions.assertEquals("application/json; charset=utf-8", bytes.contentType());
        return JsonParser
            .parseString(new String(bytes.body(), java.nio.charset.StandardCharsets.UTF_8))
            .getAsJsonObject();
    }

    @Test
    void testRoutesUseExpectedMethodsAndPaths() {
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(new FakeLibrary());
        Assertions.assertEquals(2, endpoint.routes().size());
        Assertions.assertEquals("POST", route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH).method());
        Assertions.assertEquals("GET", route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH).method());
    }

    @Test
    void testBothEndpointsRequireValidBearerToken() {
        AuthHttpEndpoint authEndpoint = new AuthHttpEndpoint(() -> "");
        authEndpoint.issueToken();
        FakeLibrary library = new FakeLibrary();
        library.status = status(false, false);
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);
        HttpRoute statusRoute = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH);
        HttpRoute installRoute = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH);

        for (String auth : new String[] {null, "", "Bearer ", "Bearer wrong-token", "Basic abc"}) {
            HttpResponse statusResponse =
                    respond(statusRoute, request("GET", OpenH264HttpEndpoint.STATUS_PATH, auth, new byte[0]));
            Assertions.assertEquals(
                    HttpResponseStatus.UNAUTHORIZED,
                    ((HttpResponse.Bytes) statusResponse).status(),
                    "无效凭据必须 401: " + auth
            );
            Assertions.assertEquals("unauthorized", json(statusResponse).get("code").getAsString());

            HttpResponse installResponse =
                    respond(installRoute, request("POST", OpenH264HttpEndpoint.INSTALL_PATH, auth, BODY));
            Assertions.assertEquals(HttpResponseStatus.UNAUTHORIZED, ((HttpResponse.Bytes) installResponse).status());
        }
        Assertions.assertEquals(0, library.statusCalls, "未通过鉴权不得触达库操作");
        Assertions.assertEquals(0, library.installCalls);
    }

    @Test
    void testStatusReturnsLibrarySnapshot() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        library.status = status(true, false);
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);

        HttpResponse response = respond(
                route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH),
                request("GET", OpenH264HttpEndpoint.STATUS_PATH, "bearer " + token, new byte[0])
        );

        Assertions.assertEquals(HttpResponseStatus.OK, ((HttpResponse.Bytes) response).status());
        JsonObject obj = json(response);
        Assertions.assertTrue(obj.get("ok").getAsBoolean());
        Assertions.assertTrue(obj.get("installed").getAsBoolean());
        Assertions.assertFalse(obj.get("loaded").getAsBoolean());
        Assertions.assertTrue(obj.get("enabled").getAsBoolean());
        Assertions.assertEquals("linux", obj.get("platform").getAsString());
        Assertions.assertEquals("libopenh264-2.6.0-linux64.8.so.bz2", obj.get("archiveName").getAsString());
        Assertions.assertTrue(obj.get("downloadUrl").getAsString().startsWith("https://ciscobinary.openh264.org/"));
        Assertions.assertEquals(OpenH264Loader.LICENSE_URL, obj.get("licenseUrl").getAsString());
    }

    @Test
    void testInstallSuccessForwardsBodyAndReportsRestartRequirement() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        library.status = status(true, false);
        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.INSTALLED, "OpenH264 已安装");
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);

        HttpResponse response = respond(
                route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH),
                request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY)
        );

        Assertions.assertEquals(HttpResponseStatus.OK, ((HttpResponse.Bytes) response).status());
        Assertions.assertArrayEquals(BODY, library.installedBytes);
        JsonObject obj = json(response);
        Assertions.assertTrue(obj.get("ok").getAsBoolean());
        Assertions.assertTrue(obj.get("restartRequired").getAsBoolean(), "library 尚未 loaded 时必须提示重启生效");

        library.status = status(true, true);
        HttpResponse ready = respond(
                route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH),
                request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY)
        );
        Assertions.assertFalse(json(ready).get("restartRequired").getAsBoolean(), "已加载时无需再提示重启");
    }

    @Test
    void testInstallEmptyBodyRejectedBeforeLoader() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);

        HttpResponse response = respond(
                route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH),
                request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, new byte[0])
        );

        Assertions.assertEquals(HttpResponseStatus.BAD_REQUEST, ((HttpResponse.Bytes) response).status());
        Assertions.assertEquals("empty_body", json(response).get("code").getAsString());
        Assertions.assertEquals(0, library.installCalls);
    }

    @Test
    void testInstallFailureMappings() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);
        HttpRoute installRoute = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH);

        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.INVALID_FILE, "校验未通过");
        HttpResponse invalid =
                respond(installRoute, request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.UNPROCESSABLE_ENTITY, ((HttpResponse.Bytes) invalid).status());
        Assertions.assertEquals("invalid_file", json(invalid).get("code").getAsString());
        Assertions.assertEquals("校验未通过", json(invalid).get("message").getAsString());

        library.installResult = new OpenH264Loader.InstallResult(
                OpenH264Loader.InstallStatus.UNSUPPORTED_PLATFORM,
                "不支持"
        );
        HttpResponse unsupported =
                respond(installRoute, request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.UNPROCESSABLE_ENTITY, ((HttpResponse.Bytes) unsupported).status());
        Assertions.assertEquals("unsupported_platform", json(unsupported).get("code").getAsString());

        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.IO_ERROR, "写入失败");
        HttpResponse ioError =
                respond(installRoute, request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, ((HttpResponse.Bytes) ioError).status());
        Assertions.assertEquals("io_error", json(ioError).get("code").getAsString());
    }

    @Test
    void testLibraryWorkCompletesOnInjectedExecutor() throws Exception {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        library.status = status(false, false);
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library, executor);
            HttpRoute statusRoute = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH);

            HttpResponse response = statusRoute
                .handle(request("GET", OpenH264HttpEndpoint.STATUS_PATH, "Bearer " + token, new byte[0]))
                .toCompletableFuture()
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

            Assertions.assertEquals(HttpResponseStatus.OK, ((HttpResponse.Bytes) response).status());
            Assertions.assertEquals(1, library.statusCalls);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testTokenRevocationImmediatelyRejectsRequests() {
        AuthHttpEndpoint auth = new AuthHttpEndpoint(() -> "");
        String token = auth.issueToken();
        FakeLibrary library = new FakeLibrary();
        library.status = status(false, false);
        OpenH264HttpEndpoint endpoint = new OpenH264HttpEndpoint(library);
        HttpRoute statusRoute = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH);

        Assertions.assertEquals(
                HttpResponseStatus.OK,
                ((HttpResponse.Bytes) respond(
                        statusRoute,
                        request("GET", OpenH264HttpEndpoint.STATUS_PATH, "Bearer " + token, new byte[0])
                ))
                    .status()
        );
        AccessTokens.rotateKey();
        Assertions.assertEquals(
                HttpResponseStatus.UNAUTHORIZED,
                ((HttpResponse.Bytes) respond(
                        statusRoute,
                        request("GET", OpenH264HttpEndpoint.STATUS_PATH, "Bearer " + token, new byte[0])
                ))
                    .status()
        );
    }
}
