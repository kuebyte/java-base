package io.github.kuebyte.base.feign.codec;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Request;
import feign.Response;
import io.github.kuebyte.base.core.exception.BusinessException;
import io.github.kuebyte.base.feign.exception.FeignDownstreamException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenFeign 统一错误解码器单元测试：验证标准信封解析、非 JSON 兜底及敏感正文不外泄。
 */
class ApiResponseErrorDecoderTest {

    private final ApiResponseErrorDecoder decoder = new ApiResponseErrorDecoder(new ObjectMapper(), 1024);

    @Test
    void shouldDecodeStandardJsonEnvelopeIntoBusinessException() {
        Response response = buildResponse(
                404,
                "{\"code\":40401,\"message\":\"空间不存在\",\"reason\":\"space_not_found\"}"
        );

        Exception decoded = decoder.decode("UserFeignClient#getSpaceById(Long)", response);

        assertThat(decoded).isInstanceOf(FeignDownstreamException.class).isInstanceOf(BusinessException.class);
        FeignDownstreamException ex = (FeignDownstreamException) decoded;
        assertThat(ex.getMethodKey()).isEqualTo("UserFeignClient#getSpaceById(Long)");
        assertThat(ex.getDownstreamStatus()).isEqualTo(404);
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        assertThat(ex.getCode()).isEqualTo(40401);
        assertThat(ex.getMessage()).isEqualTo("空间不存在");
        assertThat(ex.getReason()).isEqualTo("space_not_found");
        assertThat(ex.isNotFound()).isTrue();
        assertThat(ex.isClientError()).isTrue();
        assertThat(ex.isServerError()).isFalse();
    }

    @Test
    void shouldHandleNonJsonHtmlAndEmptyBodiesWithoutLeakingRawContent() {
        String sensitiveHtml = "<html><body>502 Bad Gateway - internal_db_password=super-secret</body></html>";
        Response htmlResponse = buildResponse(502, sensitiveHtml);

        Exception decodedHtml = decoder.decode("RecallFeignClient#recall()", htmlResponse);
        assertThat(decodedHtml).isInstanceOf(FeignDownstreamException.class);
        FeignDownstreamException htmlEx = (FeignDownstreamException) decodedHtml;
        assertThat(htmlEx.getDownstreamStatus()).isEqualTo(502);
        assertThat(htmlEx.getCode()).isEqualTo(503);
        assertThat(htmlEx.getReason()).isEqualTo("downstream_unavailable");
        assertThat(htmlEx.getMessage()).doesNotContain("super-secret").doesNotContain("<html>");
        assertThat(htmlEx.isServerError()).isTrue();

        Response emptyResponse = buildResponse(429, "");
        Exception decodedEmpty = decoder.decode("ContentFeignClient#like()", emptyResponse);
        FeignDownstreamException emptyEx = (FeignDownstreamException) decodedEmpty;
        assertThat(emptyEx.getDownstreamStatus()).isEqualTo(429);
        assertThat(emptyEx.getCode()).isEqualTo(429);
        assertThat(emptyEx.getReason()).isEqualTo("rate_limited");
    }

    private static Response buildResponse(int status, String body) {
        Request request = Request.create(
                Request.HttpMethod.GET,
                "http://user-service/internal/api/v1/spaces/1",
                Collections.emptyMap(),
                null,
                StandardCharsets.UTF_8,
                null
        );
        return Response.builder()
                .status(status)
                .reason("Error")
                .request(request)
                .headers(Collections.emptyMap())
                .body(body, StandardCharsets.UTF_8)
                .build();
    }
}
