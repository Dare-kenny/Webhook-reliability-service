package io.github.darekenny.webhook_reliability_service.controllers;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

/** Fills a parameter with the caller's user id. Every query on user data must filter by it. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@AuthenticationPrincipal(expression = "id()", errorOnInvalidType = true)
@interface CurrentUser {

}
