package io.github.kuebyte.base.id;

/**
 * 号段存储抽象接口，解耦数据库持久层与单元测试。
 */
public interface SegmentStore {

    /**
     * 原子推进指定 bizTag 的号段并返回最新分配的号段区间 {@code (maxId - step, maxId]}。
     *
     * @param bizTag        业务标签
     * @param requestedStep 本次申请步长（>1 时按该动态步长推进；<=1 时使用存储表默认步长）
     * @param description   自动初始化记录时写入的业务说明
     * @return 最新分配的号段记录
     */
    IdSegment allocateSegment(String bizTag, long requestedStep, String description);

    /**
     * 只读查询指定 bizTag 的当前号段元数据（不推进 max_id）。
     */
    IdSegment getSegment(String bizTag);
}
