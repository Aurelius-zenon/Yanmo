package com.yanmo.app.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;

/**
 * 调度参数的装配：优先读 classpath 里的契约文件，缺失时回退内置默认值。
 *
 * <p>把“读文件”放在配置层而不是 {@link FsrsScheduler} 里，
 * 是为了让调度器保持纯计算——单元测试可以直接 {@code new FsrsScheduler(FsrsParams.defaults())}，
 * 不需要文件系统、也不需要 Spring 容器。</p>
 */
@Configuration
public class ScheduleConfig {

    private static final Logger log = LoggerFactory.getLogger(ScheduleConfig.class);

    /** 与 Python 共用同一份参数的 Java 侧副本。 */
    private static final String PARAMS_LOCATION = "contracts/fsrs-params.json";

    @Bean
    public FsrsParams fsrsParams(ObjectMapper mapper) {
        ClassPathResource resource = new ClassPathResource(PARAMS_LOCATION);
        try (InputStream input = resource.getInputStream()) {
            FsrsParams params = FsrsParams.load(input, mapper);
            log.info("FSRS 参数已加载: {} (retention={}, learningSteps={})",
                    PARAMS_LOCATION, params.desiredRetention(), params.learningStepsSeconds().length);
            return params;
        } catch (Exception ex) {
            log.warn("FSRS 参数加载失败，回退内置默认值: {}", ex.getMessage());
            return FsrsParams.defaults();
        }
    }
}
