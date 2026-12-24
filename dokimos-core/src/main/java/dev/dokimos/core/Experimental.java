package dev.dokimos.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a type or method that may still change or disappear in any minor release. The release notes say
 * so when that happens. If a type is marked, its members and nested types are experimental too.
 *
 * <p>Everything else that is public is stable, except for packages with {@code internal} in their name.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR})
public @interface Experimental {}
