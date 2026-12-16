package ru.library.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@ConditionalOnBean(ApiAuditInterceptor.class)
public class WebConfig implements WebMvcConfigurer {
  private final ApiAuditInterceptor apiAuditInterceptor;

  public WebConfig(ApiAuditInterceptor apiAuditInterceptor) {
    this.apiAuditInterceptor = apiAuditInterceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(apiAuditInterceptor);
  }
}
