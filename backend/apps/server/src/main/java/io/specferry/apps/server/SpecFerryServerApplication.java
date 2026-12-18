package io.specferry.apps.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 服务端入口。模块化单体：MVC、Security、Bean Validation、JDBC、Flyway，MySQL 8.4（docs/00 ADR-001）。
 *
 * <p>显式排除 {@link UserDetailsServiceAutoConfiguration}：首次安装无默认密码，不得因为缺少登录实现而生成默认账号（docs/04 §1）。
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
@EnableScheduling
public class SpecFerryServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SpecFerryServerApplication.class, args);
    }
}
