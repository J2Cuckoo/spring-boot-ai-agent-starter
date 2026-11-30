package com.agent.config;

import com.agent.contract.AgentTool;
import com.agent.contract.Tool;
import com.agent.tool.ToolAnnotations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 注解工具注册表：扫描每个 Spring Bean 上带 {@code @AgentTool} 的 public 方法并登记为工具。
 * Agent 装配经 {@code toolSource} 延迟取用（解耦 Bean 初始化顺序），宿主无需任何额外注册动作。
 * <p>扫描按 Bean 的目标类去重（含 AOP 代理）；注解缺失说明、参数未标注等注册期错误直接抛出，
 * 启动即失败，不静默漏注册。</p>
 */
public final class AnnotatedToolRegistry implements BeanPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(AnnotatedToolRegistry.class);

    private final Map<Class<?>, Boolean> scanned = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Tool> tools = new CopyOnWriteArrayList<>();

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof AnnotatedToolRegistry || bean instanceof com.agent.Agent) {
            return bean;
        }
        Class<?> type = AopUtils.getTargetClass(bean);
        if (scanned.putIfAbsent(type, Boolean.TRUE) == null) {
            List<Tool> found = ToolAnnotations.scan(bean);
            if (!found.isEmpty()) {
                tools.addAll(found);
                log.info("发现注解工具 {}: {}（Bean: {}）",
                        found.stream().map(Tool::name).toList(), type.getName(), beanName);
            }
        }
        return bean;
    }

    /** 当前已登记的全部注解工具。 */
    public List<Tool> all() {
        return List.copyOf(tools);
    }
}
