package io.leavesfly.jimi.core.checkpoint;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 单个文件在某次改动前的快照
 *
 * @param path          文件绝对路径
 * @param blobId        内容 blob 的标识（内容哈希）；{@code existedBefore} 为 false 时该字段为 null
 * @param existedBefore 改动前文件是否存在。为 false 表示这是新建文件，回滚时应当删除它，
 *                      而不是写入空内容——后者会留下一个本不该存在的空文件
 * @param size          原文件字节数，仅用于展示
 */
public record FileSnapshot(@JsonProperty("path") String path,
                           @JsonProperty("blobId") String blobId,
                           @JsonProperty("existedBefore") boolean existedBefore,
                           @JsonProperty("size") long size) {

    /**
     * 记录一个改动前不存在的文件（新建场景）
     */
    public static FileSnapshot absent(String path) {
        return new FileSnapshot(path, null, false, 0L);
    }

    /**
     * 记录一个改动前已存在的文件
     */
    public static FileSnapshot existing(String path, String blobId, long size) {
        return new FileSnapshot(path, blobId, true, size);
    }
}
