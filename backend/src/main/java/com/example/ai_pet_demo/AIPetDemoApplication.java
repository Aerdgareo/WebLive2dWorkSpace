package com.example.ai_pet_demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.http.HttpClient;
import java.time.Duration;

// tools 包下是 AI 可调用的文件工具，不在启动类所在包内，需要一起扫描
@SpringBootApplication(scanBasePackages = {"com.example.ai_pet_demo", "tools"})
@EnableScheduling   // 开启定时任务功能：没有这一行，下面写的 @Scheduled 全部不会执行
public class AIPetDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(AIPetDemoApplication.class, args);
    }

    /**
     * 对话流、定时任务、记忆抽取共用一个 HTTP 客户端：
     * 连接池和线程只建一份，不必每个服务各起一套。
     */
    @Bean
    public HttpClient modelHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }
}
