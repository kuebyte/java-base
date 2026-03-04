package io.github.kuebyte.base.storage;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

/**
 * 通用对象存储客户端接口，屏蔽 MinIO / AWS S3 / OSS / R2 底层实现差异。
 */
public interface ObjectStorageClient {

    /**
     * 使用公网预签名端点离线生成 HTTP PUT 直传预签名地址。
     *
     * @param key           对象路径（自动去除首尾空白及前导 "/"）
     * @param contentType   可选 MIME 类型（非空时校验白名单并纳入 SigV4 签名与 headers 回传）
     * @param expireSeconds 预签名有效期（秒，<=0 时回退默认配置，允许范围 1s ~ 7d）
     * @return 预签名结果
     */
    PresignPutResult presignPutObject(String key, String contentType, long expireSeconds);

    /**
     * 通过服务端内网端点流式上传对象，并返回拼装后的公开访问 URL。
     */
    String putObject(String key, InputStream inputStream, long contentLength, String contentType);

    /**
     * 通过服务端内网端点上传字节数组，并返回拼装后的公开访问 URL。
     */
    default String putObject(String key, byte[] content, String contentType) {
        if (content == null) {
            throw new IllegalArgumentException("上传字节数组不能为空");
        }
        return putObject(key, new ByteArrayInputStream(content), content.length, contentType);
    }

    /**
     * 通过服务端内网端点删除指定对象。
     */
    void deleteObject(String key);

    /**
     * 根据配置的 publicBaseUrl 与对象键规范拼接公开访问地址。
     */
    String publicUrl(String key);

    /**
     * 校验待上传文件大小是否符合 maxFileSize 上限。
     */
    void validateFileSize(long size);

    /**
     * 校验 MIME 类型是否在允许白名单中（支持 image/* 前缀通配并自动忽略 ; charset=... 参数）。
     */
    void validateContentType(String contentType);

    /**
     * 一次性校验文件大小与 MIME 类型。
     */
    default void validateUpload(long size, String contentType) {
        validateFileSize(size);
        validateContentType(contentType);
    }
}
