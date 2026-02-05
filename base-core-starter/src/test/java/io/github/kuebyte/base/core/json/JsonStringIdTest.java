package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kuebyte.base.core.exception.ErrorCode;
import io.github.kuebyte.base.core.response.ApiResponse;
import lombok.Data;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 测试 @JsonStringId、@JsonStringIdList（List/Set/Collection 及空白过滤）、JsonUtils 与标准 ApiResponse 协议。
 */
class JsonStringIdTest {

    private static final long BIG_ID_1 = 9007199254740993L; // 2^53 + 1，超过 JS MAX_SAFE_INTEGER
    private static final long BIG_ID_2 = 9007199254740995L;

    @Data
    static class SampleDto {
        @JsonProperty("user_id")
        @JsonStringId
        private Long userId;

        @JsonProperty("space_id")
        @JsonStringId
        private long spaceId;

        @JsonProperty("member_ids")
        @JsonStringIdList
        private List<Long> memberIds;
    }

    @Data
    static class CollectionSampleDto {
        @JsonProperty("id_set")
        @JsonStringIdList
        private Set<Long> idSet;

        @JsonProperty("sorted_ids")
        @JsonStringIdList
        private SortedSet<Long> sortedIds;

        @JsonProperty("raw_collection")
        @JsonStringIdList
        private Collection<Long> rawCollection;
    }

    @Test
    void shouldSerializeAndDeserializeBigInt64AsStringAndNumber() throws Exception {
        ObjectMapper mapper = JsonUtils.createObjectMapper(false);

        SampleDto dto = new SampleDto();
        dto.setUserId(BIG_ID_1);
        dto.setSpaceId(BIG_ID_2);
        dto.setMemberIds(List.of(BIG_ID_1, BIG_ID_2));

        String json = mapper.writeValueAsString(dto);
        JsonNode root = mapper.readTree(json);

        // 对外序列化必须为 JSON String，避免前端 JS 精度丢失
        assertThat(root.get("user_id").isTextual()).isTrue();
        assertThat(root.get("user_id").asText()).isEqualTo("9007199254740993");
        assertThat(root.get("space_id").isTextual()).isTrue();
        assertThat(root.get("space_id").asText()).isEqualTo("9007199254740995");
        assertThat(root.get("member_ids").get(0).isTextual()).isTrue();
        assertThat(root.get("member_ids").get(0).asText()).isEqualTo("9007199254740993");

        // 反序列化：接受 JSON String
        SampleDto fromString = mapper.readValue(json, SampleDto.class);
        assertThat(fromString.getUserId()).isEqualTo(BIG_ID_1);
        assertThat(fromString.getSpaceId()).isEqualTo(BIG_ID_2);
        assertThat(fromString.getMemberIds()).containsExactly(BIG_ID_1, BIG_ID_2);

        // 反序列化：同时兼容 JSON Number 与字符串混合输入
        String mixedJson = """
                {
                  "user_id": 9007199254740993,
                  "space_id": "9007199254740995",
                  "member_ids": [9007199254740993, "9007199254740995"]
                }
                """;
        SampleDto fromMixed = mapper.readValue(mixedJson, SampleDto.class);
        assertThat(fromMixed.getUserId()).isEqualTo(BIG_ID_1);
        assertThat(fromMixed.getSpaceId()).isEqualTo(BIG_ID_2);
        assertThat(fromMixed.getMemberIds()).containsExactly(BIG_ID_1, BIG_ID_2);
    }

    @Test
    void shouldSupportSetSortedSetCollectionAndFilterBlankOrNullElements() throws Exception {
        ObjectMapper mapper = JsonUtils.createObjectMapper(false);

        String payload = """
                {
                  "id_set": ["9007199254740995", "   ", null, 9007199254740993, "9007199254740995"],
                  "sorted_ids": ["9007199254740995", "", 9007199254740993],
                  "raw_collection": [" 9007199254740993 ", null, "  ", 9007199254740995]
                }
                """;
        CollectionSampleDto parsed = mapper.readValue(payload, CollectionSampleDto.class);
        assertThat(parsed.getIdSet())
                .isInstanceOf(LinkedHashSet.class)
                .containsExactly(BIG_ID_2, BIG_ID_1);
        assertThat(parsed.getSortedIds())
                .isInstanceOf(TreeSet.class)
                .containsExactly(BIG_ID_1, BIG_ID_2);
        assertThat(parsed.getRawCollection()).containsExactly(BIG_ID_1, BIG_ID_2);

        // 序列化 Set / SortedSet / Collection 为字符串数组
        String serialized = mapper.writeValueAsString(parsed);
        JsonNode root = mapper.readTree(serialized);
        assertThat(root.get("id_set").get(0).isTextual()).isTrue();
        assertThat(root.get("id_set").get(0).asText()).isEqualTo("9007199254740995");
        assertThat(root.get("sorted_ids").get(0).asText()).isEqualTo("9007199254740993");
        assertThat(root.get("raw_collection").get(1).asText()).isEqualTo("9007199254740995");
    }

    @Test
    void shouldHandleBlankAndInvalidStringId() throws Exception {
        ObjectMapper mapper = JsonUtils.createObjectMapper(false);

        SampleDto blank = mapper.readValue("""
                {"user_id": "   ", "space_id": "0", "member_ids": ["", "   ", null, "9007199254740993"]}
                """, SampleDto.class);
        assertThat(blank.getUserId()).isNull();
        assertThat(blank.getSpaceId()).isEqualTo(0L);
        assertThat(blank.getMemberIds()).containsExactly(BIG_ID_1);

        assertThatThrownBy(() -> mapper.readValue("""
                {"user_id": "not-a-number"}
                """, SampleDto.class)).isInstanceOf(Exception.class);
    }

    @Test
    void shouldSerializeStandardApiResponseEnvelope() throws Exception {
        ObjectMapper mapper = JsonUtils.createObjectMapper(false);

        String okJson = mapper.writeValueAsString(ApiResponse.ok("hello"));
        JsonNode okNode = mapper.readTree(okJson);
        assertThat(okNode.get("code").asInt()).isEqualTo(0);
        assertThat(okNode.get("message").asText()).isEqualTo("ok");
        assertThat(okNode.get("data").asText()).isEqualTo("hello");
        assertThat(okNode.has("success")).isFalse();

        String emptyOkJson = mapper.writeValueAsString(ApiResponse.ok());
        JsonNode emptyOkNode = mapper.readTree(emptyOkJson);
        assertThat(emptyOkNode.get("code").asInt()).isEqualTo(0);
        assertThat(emptyOkNode.has("data")).isFalse();

        ApiResponse<Void> err = ApiResponse.error(ErrorCode.BAD_REQUEST, "参数非法");
        assertThat(err.isSuccess()).isFalse();
        JsonNode errNode = mapper.readTree(mapper.writeValueAsString(err));
        assertThat(errNode.get("code").asInt()).isEqualTo(400);
        assertThat(errNode.get("message").asText()).isEqualTo("参数非法");
        assertThat(errNode.has("data")).isFalse();
    }
}
