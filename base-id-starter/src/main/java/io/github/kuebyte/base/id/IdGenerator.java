package io.github.kuebyte.base.id;

import java.util.List;
import java.util.Map;

/**
 * 分布式唯一 ID 生成器统一接口（输出 63 位正整数空间唯一 ID，对外 JSON 建议结合 {@code @JsonStringId} 序列化为字符串）。
 */
public interface IdGenerator {

    /**
     * 为指定业务标签生成单个分布式唯一正整数 ID。
     *
     * @param bizTag 业务标签（如 user_id / post_id / order_id）
     * @return 正整数唯一 ID
     */
    long nextId(String bizTag);

    /**
     * 为指定业务标签批量生成 count 个分布式唯一正整数 ID。
     */
    List<Long> nextIds(String bizTag, int count);

    /**
     * 查询指定业务标签的发号器当前是否处于 Snowflake 本地降级模式。
     */
    boolean isDegraded(String bizTag);

    /**
     * 获取当前已创建的所有业务发号器运行态指标快照。
     */
    Map<String, GeneratorStats> stats();
}
