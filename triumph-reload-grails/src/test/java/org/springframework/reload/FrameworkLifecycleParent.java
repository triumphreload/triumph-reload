package org.springframework.reload;

import org.springframework.context.support.ApplicationObjectSupport;

/**
 * Framework superclass that does not declare {@code setApplicationContext}.
 * The callback lives on {@link ApplicationObjectSupport}.
 */
public class FrameworkLifecycleParent extends ApplicationObjectSupport {
}
