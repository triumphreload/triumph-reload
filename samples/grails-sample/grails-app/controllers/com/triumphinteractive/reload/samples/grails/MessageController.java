package com.triumphinteractive.reload.samples.grails;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import jakarta.servlet.http.HttpServletRequest;
import grails.artefact.Interceptor;
import org.apache.grails.core.cli.ApplicationCommand;
import org.springframework.context.ApplicationContext;
import org.springframework.context.MessageSource;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Exposes the reloadable Grails sample response over HTTP. */
@RestController
public class MessageController {
    private static final String TAG_LIBRARY_LOOKUP = "gspTagLibraryLookup";
    private final MessageService messageService;
    private final LateService lateService;
    private final MessageSource messageSource;
    private final Environment environment;
    private final ApplicationContext applicationContext;

    /**
     * Creates the sample controller.
     *
     * @param messageService reloadable service
     * @param lateService service added after application startup
     * @param applicationContext active Grails application context
     * @param environment active application configuration
     */
    public MessageController(
        final MessageService messageService,
        final LateService lateService,
        final ApplicationContext applicationContext,
        final Environment environment
    ) {
        this.messageService = Objects.requireNonNull(messageService, "messageService");
        this.lateService = Objects.requireNonNull(lateService, "lateService");
        this.applicationContext = Objects.requireNonNull(applicationContext, "applicationContext");
        this.messageSource = this.applicationContext.getBean("messageSource", MessageSource.class);
        this.environment = Objects.requireNonNull(environment, "environment");
    }

    /**
     * Returns the current service response.
     *
     * @return a non-null response
     */
    @GetMapping("/")
    public String index() {
        return messageService.message();
    }

    /**
     * Reports the live process, injected singleton identity, and current service behavior.
     *
     * @return a stable, machine-parseable Tier 1.5 observation
     */
    @GetMapping("/tier15")
    public String tier15() {
        return tier15Response(messageService);
    }

    /** Reports this controller's identity and reloadable controller behavior. */
    @GetMapping("/tier15-controller")
    public String tier15Controller() {
        return "pid=" + ProcessHandle.current().pid()
            + "|identity=" + System.identityHashCode(this)
            + "|message=" + controllerMessage();
    }

    /** Reports whether the Java interceptor ran for this request and its baseline evidence. */
    @GetMapping("/interceptor")
    public String interceptor(final HttpServletRequest request) {
        final Object interceptor = applicationContext.getBeansOfType(Interceptor.class).values().stream()
            .filter(candidate -> candidate.getClass().getName().equals(EvidenceInterceptor.class.getName()))
            .findFirst()
            .orElse(null);
        final Object evidence = request.getAttribute(EvidenceInterceptor.REQUEST_ATTRIBUTE);
        return interceptorResponse(this, interceptor, evidence != null, evidence == null ? "absent" : String.valueOf(evidence));
    }

    static String interceptorResponse(
        final Object controller,
        final Object interceptor,
        final boolean ran,
        final String evidence
    ) {
        return "pid=" + ProcessHandle.current().pid()
            + "|identity=" + System.identityHashCode(controller)
            + "|interceptorIdentity=" + (interceptor == null ? 0 : System.identityHashCode(interceptor))
            + "|ran=" + ran
            + "|evidence=" + evidence;
    }

    @GetMapping("/command")
    public String command() {
        final Object command = applicationContext.getBeansOfType(ApplicationCommand.class).values().stream()
            .filter(candidate -> candidate.getClass().getName().equals(EvidenceCommand.class.getName()))
            .findFirst()
            .orElse(null);
        final String evidence;
        if (command == null) {
            evidence = "absent";
        } else {
            try {
                evidence = String.valueOf(command.getClass().getMethod("evidence").invoke(command));
            } catch (final ReflectiveOperationException exception) {
                return commandResponse(this, command, true,
                    "unavailable: " + exception.getClass().getSimpleName());
            }
        }
        return commandResponse(this, command, command != null, evidence);
    }

    static String commandResponse(
        final Object controller,
        final Object command,
        final boolean registered,
        final String evidence
    ) {
        return "pid=" + ProcessHandle.current().pid()
            + "|identity=" + System.identityHashCode(controller)
            + "|commandIdentity=" + (command == null ? 0 : System.identityHashCode(command))
            + "|registered=" + registered
            + "|evidence=" + evidence;
    }

    /** Returns the controller-owned baseline used by the enhanced-redefinition proof. */
    public String controllerMessage() {
        return "grails-v1";
    }

    static String tier15Response(final MessageService service) {
        return "pid=" + ProcessHandle.current().pid()
            + "|identity=" + System.identityHashCode(service)
            + "|message=" + service.message();
    }

    /**
     * Returns the newly discovered service response.
     *
     * @return a non-null tier 2 verification response
     */
    @GetMapping("/late")
    public String late() {
        return lateService.message();
    }

    /**
     * Returns the current localized sample greeting.
     *
     * @return a non-null message-source value
     */
    @GetMapping("/i18n")
    public String i18n() {
        return messageSource.getMessage("sample.greeting", null, Locale.ROOT);
    }

    /**
     * Returns the configuration value used to verify context rebuild publication.
     *
     * @return a non-null configuration value
     */
    @GetMapping("/config")
    public String config() {
        return Objects.requireNonNull(environment.getProperty("triumph.probe"), "triumph.probe");
    }

    /**
     * Renders a GSP view through the Grails page renderer to verify template cache eviction.
     *
     * <p>The renderer is resolved by bean name so this controller keeps no compile-time dependency
     * on GSP, and reports {@code absent} when the active context exposes no renderer.</p>
     *
     * @return a non-null rendered template, trimmed of surrounding whitespace
     */
    @GetMapping("/gsp")
    public String gsp() {
        return renderGsp("/message/probe");
    }

    /**
     * Reports Grails' lookup-bean and Java TagLib identities together with the rendered GSP tag.
     *
     * @return a stable, machine-parseable Java TagLib observation
     */
    @GetMapping("/taglib")
    public String taglib() {
        if (!applicationContext.containsBean(TAG_LIBRARY_LOOKUP)) {
            return taglibResponse(null, null, "lookup-absent", "unresolved");
        }
        final Object lookup = applicationContext.getBean(TAG_LIBRARY_LOOKUP);
        try {
            final Object taglib = lookup.getClass()
                .getMethod("lookupTagLibrary", String.class, String.class)
                .invoke(lookup, "triumph", "evidence");
            if (!(taglib instanceof groovy.lang.GroovyObject)) {
                return taglibResponse(lookup, null, "unavailable", renderGsp("/message/taglib"));
            }
            final Object invocation = ((groovy.lang.GroovyObject) taglib).invokeMethod("evidence", Map.of());
            return taglibResponse(lookup, taglib, String.valueOf(invocation), renderGsp("/message/taglib"));
        } catch (final ReflectiveOperationException exception) {
            return taglibResponse(lookup, null, "unavailable: " + exception.getClass().getSimpleName(), "unresolved");
        }
    }

    static String taglibResponse(final Object lookup, final Object taglib, final String invocation, final String gsp) {
        return "pid=" + ProcessHandle.current().pid()
            + "|lookupIdentity=" + (lookup == null ? 0 : System.identityHashCode(lookup))
            + "|tagLibIdentity=" + (taglib == null ? 0 : System.identityHashCode(taglib))
            + "|registered=" + (taglib != null)
            + "|invocation=" + invocation
            + "|gsp=" + gsp;
    }

    private String renderGsp(final String view) {
        if (!applicationContext.containsBean("groovyPageRenderer")) {
            return "absent";
        }
        final Object renderer = applicationContext.getBean("groovyPageRenderer");
        try {
            final Object rendered = renderer.getClass()
                .getMethod("render", Map.class)
                .invoke(renderer, Map.of("view", view));
            final String text = rendered == null ? "" : String.valueOf(rendered).trim();
            // The Grails page locator resolves no classpath view in this plain-Gradle sample, so it
            // returns empty rather than throwing. Report that honestly instead of an empty success.
            return text.isEmpty() ? "unresolved" : text;
        } catch (final ReflectiveOperationException exception) {
            return "unavailable: " + exception.getClass().getSimpleName();
        }
    }

    /**
     * Reports the active domain artefact, its persistent properties, and its reloadable behavior.
     *
     * @return a non-null GORM/domain observation
     */
    @GetMapping("/domain")
    public String domain() {
        try {
            final ClassLoader loader = applicationContext.getClassLoader();
            final Class<?> domainClass = Class.forName(
                "com.triumphinteractive.reload.samples.grails.ReloadProbe", false, loader);
            final Object grailsApplication = applicationContext.getBean("grailsApplication");
            final Object artefact = grailsApplication.getClass()
                .getMethod("getArtefact", String.class, String.class)
                .invoke(grailsApplication, "Domain", domainClass.getName());
            final Object entity = domainClass.getMethod("getGormPersistentEntity").invoke(null);
            if (entity == null) {
                return domainResponse("gorm-uninitialized", artefact != null, false, "");
            }
            final Object properties = entity.getClass().getMethod("getPersistentProperties").invoke(entity);
            final String propertyNames = ((Iterable<?>) properties).iterator().hasNext()
                ? java.util.stream.StreamSupport.stream(((Iterable<?>) properties).spliterator(), false)
                    .map(property -> {
                        try {
                            return String.valueOf(property.getClass().getMethod("getName").invoke(property));
                        } catch (final ReflectiveOperationException exception) {
                            throw new IllegalStateException(exception);
                        }
                    })
                    .sorted()
                    .collect(java.util.stream.Collectors.joining(","))
                : "";
            final String behavior = String.valueOf(domainClass.getMethod("evidence").invoke(null));
            return domainResponse(behavior, artefact != null, true, propertyNames);
        } catch (final ReflectiveOperationException exception) {
            final Throwable cause = exception instanceof java.lang.reflect.InvocationTargetException invoked
                && invoked.getCause() != null
                ? invoked.getCause()
                : exception;
            final String message = cause.getMessage();
            return "unavailable: " + cause.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        }
    }

    static String domainResponse(
        final String behavior,
        final boolean artefact,
        final boolean mapped,
        final String properties
    ) {
        return behavior + "|artefact=" + artefact + "|mapped=" + mapped + "|properties=" + properties;
    }

    /**
     * Returns the Groovy probe service response, or {@code absent} until that artefact exists.
     *
     * <p>The lookup is reflective so this controller carries no compile-time dependency on a
     * Groovy class that is created while the application is already running.</p>
     *
     * @return a non-null Groovy verification response
     */
    @GetMapping("/groovy")
    public String groovy() {
        if (!applicationContext.containsBean("groovyProbeService")) {
            return groovyResponse(this, null, false, "absent");
        }
        final Object probe = applicationContext.getBean("groovyProbeService");
        try {
            return groovyResponse(
                this, probe, true, String.valueOf(probe.getClass().getMethod("message").invoke(probe)));
        } catch (final ReflectiveOperationException exception) {
            return groovyResponse(this, probe, true, "unavailable: " + exception.getClass().getSimpleName());
        }
    }

    static String groovyResponse(
        final Object controller,
        final Object probe,
        final boolean registered,
        final String message
    ) {
        return "pid=" + ProcessHandle.current().pid()
            + "|identity=" + System.identityHashCode(controller)
            + "|groovyServiceIdentity=" + (probe == null ? 0 : System.identityHashCode(probe))
            + "|registered=" + registered
            + "|message=" + message;
    }
}

