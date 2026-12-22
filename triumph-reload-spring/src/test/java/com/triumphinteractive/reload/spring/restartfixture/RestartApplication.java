package com.triumphinteractive.reload.spring.restartfixture;

import com.triumphinteractive.reload.spring.RestartEvents;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** An application whose {@code main} configures things that only {@code SpringApplication} knows about. */
@SpringBootConfiguration
@EnableAutoConfiguration
@EnableScheduling
@Import({RestartApplication.Eager.class, RestartApplication.NotLazy.class, RestartApplication.Ticker.class,
    RestartApplication.NeedsArguments.class, RestartApplication.Closing.class})
public class RestartApplication {
    public static void main(final String[] args) throws InterruptedException {
        final Thread main = Thread.currentThread();
        RestartEvents.MAIN_THREADS.add(main);
        final String async = Arrays.stream(args).filter(argument -> argument.startsWith("--async="))
            .findFirst().orElse(null);
        if (async == null) {
            run(args);
            return;
        }
        final Thread starter = new Thread(() -> {
            try {
                if (async.endsWith("late")) {
                    main.join();
                }
                run(args);
            } catch (final Throwable rejected) {
                // Its class loader can be closed already, so this must not need another class.
                RestartEvents.EVENTS.add("rejected:".concat(String.valueOf(rejected.getMessage())));
            }
        }, "application-starter");
        if (async.endsWith("foreign-loader")) {
            // A thread of the common pool does not inherit the context class loader either.
            starter.setContextClassLoader(ClassLoader.getSystemClassLoader());
        }
        starter.start();
        if (async.endsWith("joined")) {
            starter.join();
        }
    }

    private static void run(final String[] args) throws InterruptedException {
        final SpringApplication application = new SpringApplication(RestartApplication.class);
        application.addPrimarySources(List.of(ExtraSource.class));
        application.setDefaultProperties(Map.of("restart.default", "present"));
        application.addInitializers(context -> {
            RestartEvents.CONTEXTS.add(context);
            ((GenericApplicationContext) context).registerBean(FromInitializer.class, FromInitializer::new);
        });
        application.addListeners((ApplicationListener<ApplicationReadyEvent>) event ->
            RestartEvents.READY.add(event.getApplicationContext()));
        RestartEvents.STARTED.add(application.run(args));
        if (Arrays.asList(args).contains("--block")) {
            new CountDownLatch(1).await();
        }
    }

    @Bean
    ApplicationRunner recordStart(
        final Environment environment, final FromInitializer initialized, final ExtraBean extra
    ) {
        return arguments -> {
            final String greeting = environment.getProperty("greeting");
            if ("overflow".equals(greeting)) {
                overflow(0);
            }
            RestartEvents.EVENTS.add("runner:" + greeting + ":" + environment.getProperty("restart.default"));
        };
    }

    private static int overflow(final int depth) {
        return overflow(depth + 1) + 1;
    }

    public static class ExtraSource {
        @Bean
        ExtraBean extraBean() {
            return new ExtraBean();
        }
    }

    public static class ExtraBean {
    }

    public static class FromInitializer {
    }

    public static class Eager {
        public Eager(final Environment environment) {
            final String greeting = environment.getProperty("greeting");
            RestartEvents.EVENTS.add("eager:" + greeting);
            if ("broken".equals(greeting)) {
                throw new IllegalStateException("the greeting is broken");
            }
        }
    }

    @Lazy(false)
    public static class NotLazy {
        public NotLazy(final Environment environment) {
            RestartEvents.EVENTS.add("not-lazy:" + environment.getProperty("greeting"));
        }
    }

    public static class NeedsArguments {
        public NeedsArguments(final ApplicationArguments arguments, final Environment environment) {
            RestartEvents.EVENTS.add("arguments:" + environment.getProperty("greeting") + ":"
                + arguments.getOptionValues("sample"));
        }
    }

    public static class Closing implements DisposableBean {
        @Override
        public void destroy() {
            RestartEvents.DESTROYED_WITH.add(Thread.currentThread().getContextClassLoader());
        }
    }

    public static class Ticker {
        private final Environment environment;

        public Ticker(final Environment environment) {
            this.environment = environment;
        }

        @Scheduled(fixedRate = 20)
        public void tick() {
            RestartEvents.EVENTS.add("tick:" + environment.getProperty("greeting"));
        }
    }
}
