package com.sportsdata.prediction.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;

/**
 * React SPA 라우팅 지원: /api/** 이외의 경로는 모두 index.html 반환
 * → 브라우저에서 직접 URL 입력해도 React Router가 처리
 */
@Configuration
public class SpaConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/");
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SpaFallbackInterceptor());
    }

    static class SpaFallbackInterceptor implements HandlerInterceptor {
        @Override
        public boolean preHandle(HttpServletRequest request,
                                 HttpServletResponse response,
                                 Object handler) throws Exception {
            String path = request.getRequestURI();
            // API, static assets, h2-console 제외
            if (path.startsWith("/api/") || path.startsWith("/h2-console")
                    || path.contains(".") ) {
                return true;
            }
            // index.html 로 포워드
            ClassPathResource index = new ClassPathResource("static/index.html");
            if (index.exists()) {
                request.getRequestDispatcher("/index.html").forward(request, response);
                return false;
            }
            return true;
        }
    }
}
