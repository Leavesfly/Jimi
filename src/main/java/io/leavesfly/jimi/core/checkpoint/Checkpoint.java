package io.leavesfly.jimi.core.checkpoint;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 一个检查点：某次文件改动<b>之前</b>的现场
 *
 * @param id        检查点标识，单调递增序号，便于 {@code /rewind 3} 这类引用
 * @param timestamp 创建时间（毫秒）
 * @param toolName  触发本次快照的工具名
 * @param summary   人类可读的一句话说明
 * @param files     被本次改动波及的文件快照
 */
public record Checkpoint(@JsonProperty("id") int id,
                         @JsonProperty("timestamp") long timestamp,
                         @JsonProperty("toolName") String toolName,
                         @JsonProperty("summary") String summary,
                         @JsonProperty("files") List<FileSnapshot> files) {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public Checkpoint {
        files = files != null ? List.copyOf(files) : List.of();
    }

    @JsonIgnore
    public String getFormattedTime() {
        return TIME_FORMAT.format(Instant.ofEpochMilli(timestamp));
    }
}
