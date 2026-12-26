package me.sajit;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // Clean, search-friendly URL; /documentation.html keeps working.
        registry.addViewController("/docs").setViewName("forward:/documentation.html");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins("http://localhost:3000",
                        "https://sajitkhadka.com",
                        "https://exam.sajitkhadka.com",
                        "https://java-sandbox.sajitkhadka.com",
                        // The site's own addresses must be listed too: TLS ends at Cloudflare, so the app sees http and
                        // takes the page's own https requests for cross-origin ones.
                        "https://jvmpad.com",
                        "https://www.jvmpad.com"
                )
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true);
    }
}
