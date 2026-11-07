package io.leavesfly.jimi.app;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 稳定锁文件的跨进程租约；关闭时只释放锁，不删除锁文件。
 */
public final class FileLease implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private FileLease(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    public static FileLease acquire(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("资源正在被其他会话使用: " + path);
            return new FileLease(channel, lock);
        } catch (IOException | OverlappingFileLockException e) {
            channel.close();
            throw new IOException("资源正在被其他会话使用: " + path, e);
        }
    }

    /**
     * 元数据短事务等待锁；执行租约仍使用 acquire 立即拒绝竞争。
     */
    public static FileLease await(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        try {
            while (true) {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) return new FileLease(channel, lock);
                } catch (OverlappingFileLockException busy) {
                }
                if (System.nanoTime() >= deadline) throw new IOException("等待元数据锁超时: " + path);
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待元数据锁被中断", e);
                }
            }
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (lock.isValid()) lock.release();
        channel.close();
    }
}
