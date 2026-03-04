package io.github.kuebyte.base.storage;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * 浏览器/客户端直传 HTTP PUT 预签名结果，包含上传地址、规范对象键、公开访问地址、签名请求头及过期时间戳。
 */
public record PresignPutResult(
        @JsonProperty("upload_url") String uploadUrl,
        @JsonProperty("method") String method,
        @JsonProperty("object_key") String objectKey,
        @JsonProperty("public_url") String publicUrl,
        @JsonProperty("headers") @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> headers,
        @JsonProperty("expire_at") long expireAt
) {
}
