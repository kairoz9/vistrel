package kairo.vistrel.streaming.http.endpoints;

import com.google.gson.JsonObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import com.google.gson.JsonParser;
import java.util.Map;
import kairo.vistrel.streaming.http.AccessTokens;
import kairo.vistrel.streaming.http.HttpRequest;
import kairo.vistrel.streaming.http.HttpResponse;
import kairo.vistrel.streaming.http.HttpRouteTable.HttpRoute;
import kairo.vistrel.streaming.OpenH264Loader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * OpenH264 管理端点的令牌鉴权、状态查询与安装结果映射
 */
class OpenH264HttpEndpointTest {
    private static final byte[] BODY = {1, 2, 3, 4};
    private String token;
    private FakeLibrary library;
    private OpenH264HttpEndpoint endpoint;

    @BeforeEach
    void setUp() {
        AccessTokens.rotateKey();
        token = new AuthHttpEndpoint(() -> "").issueToken();
        library = new FakeLibrary();
        library.status = OpenH264Loader.InstallStatus.NOT_INSTALLED;
        endpoint = new OpenH264HttpEndpoint(library);
    }

    @AfterEach
    void resetStaticTokens() {
        AccessTokens.rotateKey();
    }

    private static final class FakeLibrary implements OpenH264HttpEndpoint.Library {
        OpenH264Loader.InstallStatus status;
        OpenH264Loader.InstallResult installResult;
        byte[] installedBytes;
        int statusCalls;
        int installCalls;

        @Override
        public OpenH264Loader.InstallStatus status() {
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

    private static HttpRoute route(OpenH264HttpEndpoint endpoint, String method, String path) {
        return endpoint
            .routes()
            .stream()
            .filter(r -> r.method().equals(method) && r.path().equals(path))
            .findFirst()
            .orElseThrow()
            .with(new HttpEndpoints.AuthMiddleware());
    }

    private static HttpRequest request(String method, String path, String auth, byte[] body) {
        Map<String, String> headers = auth == null ? Map.of() : Map.of("authorization", auth);
        return new HttpRequest(method, path, headers, body);
    }

    private static JsonObject json(HttpResponse response) {
        Assertions.assertInstanceOf(HttpResponse.Bytes.class, response);
        HttpResponse.Bytes bytes = (HttpResponse.Bytes) response;
        Assertions.assertEquals("application/json", bytes.contentType());
        return JsonParser
            .parseString(new String(bytes.body(), java.nio.charset.StandardCharsets.UTF_8))
            .getAsJsonObject();
    }

    @Test
    void testRoutesUseExpectedMethodsAndPaths() {
        Assertions.assertEquals(2, endpoint.routes().size());
        Assertions.assertEquals("POST", route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH).method());
        Assertions.assertEquals("GET", route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH).method());
    }

    @Test
    void testBothEndpointsRequireValidBearerToken() {
        library.status = OpenH264Loader.InstallStatus.NOT_INSTALLED;
        HttpRoute statusRoute = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH);
        HttpRoute installRoute = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH);

        for (String auth : new String[] {null, "", "Bearer ", "Bearer wrong-token", "Basic abc"}) {
            HttpResponse statusResponse =
                    statusRoute.handle(request("GET", OpenH264HttpEndpoint.STATUS_PATH, auth, new byte[0]));
            Assertions.assertEquals(
                    HttpResponseStatus.UNAUTHORIZED,
                    ((HttpResponse.Bytes) statusResponse).status(),
                    "无效凭据必须 401: " + auth
            );
            Assertions.assertEquals("unauthorized", json(statusResponse).get("code").getAsString());

            HttpResponse installResponse =
                    installRoute.handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, auth, BODY));
            Assertions.assertEquals(HttpResponseStatus.UNAUTHORIZED, ((HttpResponse.Bytes) installResponse).status());
        }
        Assertions.assertEquals(0, library.statusCalls, "未通过鉴权不得触达库操作");
        Assertions.assertEquals(0, library.installCalls);
    }

    @Test
    void testStatusReturnsInstallStatusAndDownloadEntry() {
        library.status = OpenH264Loader.InstallStatus.INSTALLED;

        HttpResponse response = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH)
            .handle(request("GET", OpenH264HttpEndpoint.STATUS_PATH, "bearer " + token, new byte[0]));

        Assertions.assertEquals(HttpResponseStatus.OK, ((HttpResponse.Bytes) response).status());
        JsonObject obj = json(response);
        Assertions.assertTrue(obj.get("ok").getAsBoolean());
        Assertions.assertEquals("INSTALLED", obj.get("status").getAsString());
        Assertions.assertEquals(OpenH264Loader.downloadUrl(), obj.get("downloadUrl").getAsString());
        Assertions.assertEquals(OpenH264Loader.LICENSE_URL, obj.get("licenseUrl").getAsString());
    }

    @Test
    void testInstallSuccessForwardsBodyAndReturnsMessage() {
        library.installResult = new OpenH264Loader.InstallResult(
                OpenH264Loader.InstallStatus.INSTALLED,
                "OpenH264 库已安装，重启后生效"
        );

        HttpResponse response = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH)
            .handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));

        Assertions.assertEquals(HttpResponseStatus.OK, ((HttpResponse.Bytes) response).status());
        Assertions.assertArrayEquals(BODY, library.installedBytes);
        JsonObject obj = json(response);
        Assertions.assertTrue(obj.get("ok").getAsBoolean());
        Assertions.assertEquals("OpenH264 库已安装，重启后生效", obj.get("message").getAsString());
    }

    @Test
    void testInstallEmptyBodyRejectedBeforeLoader() {
        HttpResponse response = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH)
            .handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, new byte[0]));

        Assertions.assertEquals(HttpResponseStatus.BAD_REQUEST, ((HttpResponse.Bytes) response).status());
        Assertions.assertEquals("empty_body", json(response).get("code").getAsString());
        Assertions.assertEquals(0, library.installCalls);
    }

    @Test
    void testInstallFailureMappings() {
        HttpRoute installRoute = route(endpoint, "POST", OpenH264HttpEndpoint.INSTALL_PATH);

        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.INVALID_FILE, "校验未通过");
        HttpResponse invalid =
                installRoute.handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.UNPROCESSABLE_ENTITY, ((HttpResponse.Bytes) invalid).status());
        Assertions.assertEquals("invalid_file", json(invalid).get("code").getAsString());
        Assertions.assertEquals("校验未通过", json(invalid).get("message").getAsString());

        library.installResult = new OpenH264Loader.InstallResult(
                OpenH264Loader.InstallStatus.UNSUPPORTED_PLATFORM,
                "不支持"
        );
        HttpResponse unsupported =
                installRoute.handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.UNPROCESSABLE_ENTITY, ((HttpResponse.Bytes) unsupported).status());
        Assertions.assertEquals("unsupported_platform", json(unsupported).get("code").getAsString());

        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.DISABLED, "软件编码已禁用");
        HttpResponse disabled =
                installRoute.handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.UNPROCESSABLE_ENTITY, ((HttpResponse.Bytes) disabled).status());
        Assertions.assertEquals("disabled", json(disabled).get("code").getAsString());

        library.installResult = new OpenH264Loader.InstallResult(OpenH264Loader.InstallStatus.IO_ERROR, "写入失败");
        HttpResponse ioError =
                installRoute.handle(request("POST", OpenH264HttpEndpoint.INSTALL_PATH, "Bearer " + token, BODY));
        Assertions.assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, ((HttpResponse.Bytes) ioError).status());
        Assertions.assertEquals("io_error", json(ioError).get("code").getAsString());
    }

    @Test
    void testTokenRevocationImmediatelyRejectsRequests() {
        library.status = OpenH264Loader.InstallStatus.NOT_INSTALLED;
        HttpRoute statusRoute = route(endpoint, "GET", OpenH264HttpEndpoint.STATUS_PATH);

        Assertions.assertEquals(
                HttpResponseStatus.OK,
                ((HttpResponse.Bytes) statusRoute.handle(
                        request("GET", OpenH264HttpEndpoint.STATUS_PATH, "Bearer " + token, new byte[0])
                ))
                    .status()
        );
        AccessTokens.revoke(AccessTokens.verify(token));
        Assertions.assertEquals(
                HttpResponseStatus.UNAUTHORIZED,
                ((HttpResponse.Bytes) statusRoute.handle(
                        request("GET", OpenH264HttpEndpoint.STATUS_PATH, "Bearer " + token, new byte[0])
                ))
                    .status()
        );
    }
}
