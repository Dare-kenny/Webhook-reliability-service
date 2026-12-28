package io.github.darekenny.webhook_reliability_service.config;

import java.time.Duration;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Serves the React dashboard, which dashboard/ builds into the static folder. */
@Configuration(proxyBeanMethods = false)
class DashboardConfig implements WebMvcConfigurer {

	/** The same page for every address: React reads the address and shows the right screen. */
	static final String[] PAGES = { "/", "/servers/**", "/webhooks/*", "/reports/*", "/account", "/privacy" };

	static final String[] FILES = { "/index.html", "/icon.svg", "/assets/**" };

	@Override
	public void addViewControllers(ViewControllerRegistry registry) {
		for (String page : PAGES) {
			registry.addViewController(page).setViewName("forward:/index.html");
		}
	}

	/** Names in assets/ contain a hash of the content, so a changed file always has a new name. */
	@Override
	public void addResourceHandlers(ResourceHandlerRegistry registry) {
		registry.addResourceHandler("/assets/**")
			.addResourceLocations("classpath:/static/assets/")
			.setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
	}

}
