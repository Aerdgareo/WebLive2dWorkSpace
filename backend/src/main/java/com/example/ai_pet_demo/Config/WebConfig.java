package com.example.ai_pet_demo.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 让后端直接托管前端目录：/viewer/my-library.html 等
 *
 * 目的：「我的库」管理页和 /library 接口同源，避免跨域，也不和 5500 端口页面共用 localStorage。
 *
 * 前端目录会依次尝试 ../frontend 和 frontend，
 * 这样无论从 backend 目录启动（mvnw）还是从项目根启动（IDEA 默认工作目录）都能找到。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        Path frontend = resolveFrontend();
        // 模型刚导入时 model_list.json / index.json 会变，不能让浏览器用旧缓存，
        // 否则新模型会被旧模型顶掉（每次都回源校验，没变就 304）
        registry.addResourceHandler("/viewer/**")
                .addResourceLocations(frontend.toUri().toString())
                .setCacheControl(CacheControl.noCache().mustRevalidate());
    }

    static Path resolveFrontend() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (String candidate : new String[]{"../frontend", "frontend"}) {
            Path path = cwd.resolve(candidate).normalize();
            if (Files.isDirectory(path)) {
                return path;
            }
        }
        return cwd.resolve("../frontend").normalize();
    }
}
