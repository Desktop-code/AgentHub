package com.agenthub.runtime.infra.agentscope;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 工作区读取窗口与 application.yml 的绑定。所属域：runtime。
 * <p>
 * 锁死「默认值来自配置文件」而不是散落在读方法里的硬编码：
 * 缺省配置必须等于 32,768 字符 / 2,000 行。
 */
class WorkspaceReadPropertiesTest {

    /**
     * 直接加载真实 application.yml，按前缀绑定读取窗口。
     *
     * @throws Exception YAML 读取失败
     */
    @Test
    void applicationYmlProvidesNewDefaultWindow() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        StandardEnvironment environment = new StandardEnvironment();
        // 放到最前，避免测试环境变量（若有）覆盖本文件里的窗口配置
        sources.forEach(environment.getPropertySources()::addFirst);

        WorkspaceReadProperties properties = Binder.get(environment)
                .bind("agenthub.runtime.workspace-read", WorkspaceReadProperties.class)
                .orElseGet(WorkspaceReadProperties::new);

        assertEquals(32_768, properties.getMaxChars());
        assertEquals(2_000, properties.getMaxLines());
    }
}
