package com.agent.codereviewagent.config;

import com.agent.codereviewagent.integration.github.GithubClient;
import com.agent.codereviewagent.integration.gitlab.GitlabHttpClients;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;

/** 注册 diff 等待策略、规范分支与平台出站客户端的配置。 */
@Configuration
@EnableConfigurationProperties({DiffWaitProperties.class, StandardsBranchProperties.class})
public class ReviewConfiguration {
    @Bean
    GithubClient githubClient(GithubProperties properties, ObjectMapper json) {
        return new GithubClient(properties, json);
    }

    @Bean("gitlabHttpClient")
    HttpClient gitlabHttpClient(GitlabProperties properties) {
        return GitlabHttpClients.create(properties);
    }
}
