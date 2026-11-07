package io.leavesfly.jimi.ui.desktop;

/**
 * 侧边栏会话行的预计算渲染元数据：分组/文件夹头与运行状态在列表刷新时算好，单元格只读不查服务。
 */
record RowMeta(String group, boolean running, String state, String groupHeader, String folderHeader) {
}
