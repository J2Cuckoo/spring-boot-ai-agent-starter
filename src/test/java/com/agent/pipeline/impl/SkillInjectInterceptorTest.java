package com.agent.pipeline.impl;

import ch.qos.logback.classic.Level;
import com.agent.LogCapture;
import com.agent.contract.ChatRequest;
import com.agent.contract.Message;
import com.agent.model.ModelConfig;
import com.agent.pipeline.InterceptorContext;
import com.agent.pipeline.impl.SkillInjectInterceptor.Document;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SkillInjectInterceptorTest {

    private static final String LOADED = "自动加载技能：3 个（pricing、问候（greet）、回显（echo））";

    private static ChatRequest request() {
        return ChatRequest.builder().addMessage(Message.user("你好")).build();
    }

    private static InterceptorContext ctx() {
        return new InterceptorContext("openai:m", ModelConfig.of("m", "openai", "gpt"), null);
    }

    private static SkillInjectInterceptor interceptor() {
        return SkillInjectInterceptor.of(List.of(
                Document.of("pricing", "# 定价\n说明"),
                new Document(List.of("问候（greet）", "回显（echo）"), "## 问候（greet）\n问候用\n\n## 回显（echo）\n回显用")));
    }

    @Test
    void logsAutoLoadedSkillsOncePerInteraction() {
        SkillInjectInterceptor interceptor = interceptor();
        try (LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
            interceptor.before(request(), ctx()).block();
            interceptor.before(request(), ctx()).block();

            // 每次模型交互打印一行，列出本次自动加载的全部技能
            assertThat(logs.messages()).containsExactly("openai:m " + LOADED, "openai:m " + LOADED);
            assertThat(logs.events()).allMatch(e -> e.getLevel() == Level.INFO);
        }
        // 登记技能名不改变注入文本
        assertThat(interceptor.before(request(), ctx()).block().messages().get(0).content()).isEqualTo(
                "# 可用技能\n\n# 定价\n说明\n\n---\n\n## 问候（greet）\n问候用\n\n## 回显（echo）\n回显用\n\n");
        assertThat(interceptor.skillNames()).containsExactly("pricing", "问候（greet）", "回显（echo）");
    }

    @Test
    void printsNothingWhenNoSkillIsLoaded() {
        SkillInjectInterceptor interceptor = SkillInjectInterceptor.of(List.of());
        try (LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
            ChatRequest in = request();
            // 没有加载任何技能：请求原样透传，不打印任何日志
            assertThat(interceptor.before(in, ctx()).block()).isSameAs(in);
            interceptor.before(in, ctx()).block();
            assertThat(logs.messages()).isEmpty();
        }
    }

    @Test
    void blankSkillDocumentsAreNotLoaded() {
        // 空内容的文档不构成技能：既不注入，也不计入打印
        SkillInjectInterceptor interceptor = SkillInjectInterceptor.of(List.of(
                Document.of("blank", "   "),
                Document.of("real", "# 真实\n说明")));
        try (LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
            ChatRequest in = interceptor.before(request(), ctx()).block();
            assertThat(in.messages().get(0).content()).isEqualTo("# 可用技能\n\n# 真实\n说明\n\n");
            assertThat(logs.messages()).containsExactly("openai:m 自动加载技能：1 个（real）");
            assertThat(interceptor.skillNames()).containsExactly("real");
            // 文档本身仍如实保留
            assertThat(interceptor.skillDocs()).containsExactly("   ", "# 真实\n说明");
        }
    }

    @Test
    void skillNamesFallBackToDocumentTitles() {
        // 直接传文档（未登记技能名）：每份文档按一个技能计，名称取首个标题
        SkillInjectInterceptor interceptor =
                new SkillInjectInterceptor(List.of("# 宿主技能\n说明", "没有标题的说明"));
        assertThat(interceptor.skillNames()).containsExactly("宿主技能", "未命名技能");
        try (LogCapture logs = new LogCapture(SkillInjectInterceptor.class)) {
            interceptor.before(request(), ctx()).block();
            assertThat(logs.messages()).containsExactly("openai:m 自动加载技能：2 个（宿主技能、未命名技能）");
        }
    }
}
