package com.yinyue.script;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 引擎专用线程工厂：显式大栈线程（2026-11-17 SIGSEGV 第二根因配套，见 LxScriptEngine）。
 * 用纯 Java 写：Kotlin 对 {@code Thread(Runnable, String, long)} 三参构造的
 * 重载解析在本工具链下失败，javac 无此问题。
 */
public final class BigStackThreadFactory implements ThreadFactory {

    private final String name;
    private final long stackBytes;
    private final AtomicInteger counter = new AtomicInteger(0);

    public BigStackThreadFactory(String name, long stackBytes) {
        this.name = name;
        this.stackBytes = stackBytes;
    }

    @Override
    public Thread newThread(Runnable r) {
        // ThreadGroup=null + stackSize：指定栈容量的唯一公开构造（无 (Runnable, String, long) 形式）
        Thread t = new Thread(null, r, name + "-" + counter.incrementAndGet(), stackBytes);
        t.setDaemon(true);
        return t;
    }
}
