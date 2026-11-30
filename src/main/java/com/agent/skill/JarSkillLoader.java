package com.agent.skill;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

/**
 * 从独立 jar 热加载技能：URLClassLoader + ServiceLoader。
 * 类加载器随技能实例存活（不关闭）：Skill 的类与资源由它承载，提前关闭会导致
 * 延迟类解析/资源读取失败；加载器仅被已加载技能的类引用，技能卸载后一并 GC。
 */
public final class JarSkillLoader implements SkillLoader {

    private final File jar;

    public JarSkillLoader(File jar) {
        this.jar = jar;
    }

    @Override
    public List<Skill> load() {
        try {
            URLClassLoader loader = new URLClassLoader(
                    new URL[]{jar.toURI().toURL()},
                    Thread.currentThread().getContextClassLoader());
            List<Skill> found = new ArrayList<>();
            java.util.ServiceLoader<Skill> spi = java.util.ServiceLoader.load(Skill.class, loader);
            for (Skill skill : spi) {
                found.add(skill);
            }
            return found;
        } catch (Exception e) {
            throw new IllegalStateException("热加载技能 jar 失败: " + jar, e);
        }
    }
}
