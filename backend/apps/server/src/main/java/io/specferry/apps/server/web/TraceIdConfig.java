package io.specferry.apps.server.web;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 把追踪过滤器交给安全链统一排序，并取消 Servlet 容器的自动注册，避免同一次请求过滤两遍。
 */
@Configuration(proxyBeanMethods = false)
public class TraceIdConfig {

    @Bean
    TraceIdFilter traceIdFilter() {
        return new TraceIdFilter();
    }

    @Bean
    FilterRegistrationBean<TraceIdFilter> traceIdFilterRegistration(TraceIdFilter traceIdFilter) {
        FilterRegistrationBean<TraceIdFilter> registration = new FilterRegistrationBean<>(traceIdFilter);
        registration.setEnabled(false);
        return registration;
    }
}
