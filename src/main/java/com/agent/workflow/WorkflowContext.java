package com.agent.workflow;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 贯穿工作流全程的上下文：变量、消息、轮次计数、人工信号与取消标记。
 * <p>并行分支经 {@link #child()} 获得子上下文：变量/消息/计数/信号/状态机与父共享，
 * 链路流转内容（flow）各分支隔离，汇聚点由 {@code ParallelStep} 写回父上下文。</p>
 */
public final class WorkflowContext {

    /** 人工干预信号。 */
    public record HumanSignal(boolean approved, Object payload) {
    }

    private final Map<String, Object> vars;
    private final List<String> messages;
    private final Map<String, AtomicInteger> counters;
    /** 人工信号等待点队列：并行分支可同时挂起多个 human 节点，信号按等待顺序送达。 */
    private final Queue<CompletableFuture<HumanSignal>> pendingSignals;
    private final AtomicReference<WorkflowStateMachine> stateMachine;
    private final AtomicBoolean cancelFlag;
    /** 并行分支子上下文指向父（信号/取消/状态机共享）；null 表示根上下文。 */
    private final WorkflowContext parent;
    private volatile Object flowValue;

    public WorkflowContext() {
        this.parent = null;
        this.vars = new ConcurrentHashMap<>();
        this.messages = new CopyOnWriteArrayList<>();
        this.counters = new ConcurrentHashMap<>();
        this.pendingSignals = new ConcurrentLinkedQueue<>();
        this.stateMachine = new AtomicReference<>();
        this.cancelFlag = new AtomicBoolean();
    }

    private WorkflowContext(WorkflowContext parent) {
        this.parent = parent;
        this.vars = parent.vars;
        this.messages = parent.messages;
        this.counters = parent.counters;
        this.pendingSignals = parent.pendingSignals;
        this.stateMachine = parent.stateMachine;
        this.cancelFlag = parent.cancelFlag;
        this.flowValue = parent.flowValue;   // 分支从父链当前内容起步
    }

    /** 并行分支子上下文：共享变量/消息/计数/信号/状态机，flow 各分支隔离。 */
    public WorkflowContext child() {
        return new WorkflowContext(this);
    }

    public Object get(String key) {
        return vars.get(key);
    }

    public void put(String key, Object value) {
        if (value == null) {
            vars.remove(key);
        } else {
            vars.put(key, value);
        }
    }

    public List<String> messages() {
        return messages;
    }

    /** 链路当前流转内容：start 装载输入，节点处理结果逐级下抛（并行分支各自隔离）。 */
    public Object flow() {
        return flowValue;
    }

    /** 写回链路流转内容（null 清除）。 */
    public void flow(Object content) {
        this.flowValue = content;
    }

    public void addMessage(String message) {
        messages.add(message);
    }

    /** 计数 +1 并返回新值（循环轮次、迭代计数）。 */
    public int bump(String key) {
        return counters.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    public int current(String key) {
        AtomicInteger c = counters.get(key);
        return c == null ? 0 : c.get();
    }

    void attach(WorkflowStateMachine sm) {
        stateMachine.set(sm);
    }

    public WorkflowStateMachine stateMachine() {
        return stateMachine.get();
    }

    /** 等待人工信号（每次调用生成新的等待点；多个 human 并存时各自持有等待点）。 */
    public CompletableFuture<HumanSignal> awaitHumanSignal() {
        CompletableFuture<HumanSignal> future = new CompletableFuture<>();
        pendingSignals.add(future);
        return future;
    }

    /** 发送人工信号给最早的等待点；无等待点返回 false。 */
    public boolean sendHumanSignal(boolean approved, Object payload) {
        CompletableFuture<HumanSignal> f = pendingSignals.poll();
        if (f == null) {
            return false;
        }
        return f.complete(new HumanSignal(approved, payload));
    }

    public void cancel() {
        cancelFlag.set(true);
        CompletableFuture<HumanSignal> f;
        while ((f = pendingSignals.poll()) != null) {
            f.complete(new HumanSignal(false, "cancelled"));
        }
    }

    public boolean isCancelled() {
        return (parent != null ? parent : this).cancelFlag.get();
    }
}
