package com.triumphinteractive.reload.spring.reactivefixture;

import com.triumphinteractive.reload.engine.ReloadOutcome;
import com.triumphinteractive.reload.spring.ReactiveRestartProbe;
import com.triumphinteractive.reload.spring.RestartEvents;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.context.ConfigurableApplicationContext;

/** A WebFlux application on Netty that is edited, compiled and rebuilt while it runs. */
public final class ReactiveApplication {
    public static final String CLASS_NAME = "sample.ReactiveSample";
    public static final String SOURCE_FILE = "src/main/java/sample/ReactiveSample.java";

    private ReactiveApplication() {
    }

    /**
     * Returns the source of the application.
     *
     * @param greeting text that the application answers with
     * @param member additional member, which makes the edit structural
     */
    public static String source(final String greeting, final String member) {
        return """
            package sample;

            import com.triumphinteractive.reload.spring.RestartEvents;
            import org.springframework.boot.SpringApplication;
            import org.springframework.boot.SpringBootConfiguration;
            import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
            import org.springframework.boot.context.event.ApplicationReadyEvent;
            import org.springframework.context.ApplicationListener;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;

            @SpringBootConfiguration
            @EnableAutoConfiguration
            @RestController
            public class ReactiveSample {
                %s

                public static void main(String[] args) {
                    SpringApplication application = new SpringApplication(ReactiveSample.class);
                    application.addListeners((ApplicationListener<ApplicationReadyEvent>) event ->
                        RestartEvents.READY.add(event.getApplicationContext()));
                    application.run(args);
                }

                @GetMapping("/")
                public String greeting() {
                    return "%s";
                }
            }
            """.formatted(member, greeting);
    }

    /** Runs in a JVM of its own, because the test JVM always has the servlet API and Spring MVC. */
    public static final class Probe {
        public static void main(final String[] args) throws Exception {
            final Path directory = Path.of(args[0]);
            final String port = args[1];
            final Path source = directory.resolve(SOURCE_FILE);
            Files.createDirectories(directory.resolve("src/main/resources"));
            Files.createDirectories(directory.resolve("build/resources/main"));
            final String[] arguments = {"--server.port=" + port};
            final Class<?> original = Class.forName(CLASS_NAME);
            original.getMethod("main", String[].class).invoke(null, (Object) arguments);
            final ConfigurableApplicationContext context = RestartEvents.READY.getFirst();
            System.out.println("PROBE type=" + context.getClass().getSimpleName());
            System.out.println("PROBE before=" + get(port));
            try (var engine = ReactiveRestartProbe.attach(context, directory, CLASS_NAME, arguments)) {
                // The watcher would reload the same edit again.
                engine.stop();
                Files.writeString(source, source("two", "public int added;"));
                final ReloadOutcome outcome = engine.reloadNow(List.of(source));
                System.out.println("PROBE applied=" + outcome.applied() + " " + outcome.tier() + " " + outcome.detail());
                System.out.println("PROBE after=" + get(port));
                final ConfigurableApplicationContext replacement = RestartEvents.READY.getLast();
                final Class<?> replaced = replacement.getBean("reactiveSample").getClass();
                System.out.println("PROBE contexts=" + RestartEvents.READY.size() + " previousActive="
                    + context.isActive() + " replacementActive=" + replacement.isActive());
                System.out.println("PROBE replacementType=" + replacement.getClass().getSimpleName());
                System.out.println("PROBE replacementLoader="
                    + replacement.getClassLoader().getClass().getSimpleName());
                System.out.println("PROBE classLoaderMatches="
                    + (replaced.getClassLoader() == replacement.getClassLoader()));
                System.out.println("PROBE sameClass=" + (original == replaced));
                System.out.println("PROBE addedField=" + replaced.getField("added").getType());
            }
            System.exit(0);
        }

        private static String get(final String port) throws Exception {
            return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/")).timeout(Duration.ofSeconds(10))
                    .build(), HttpResponse.BodyHandlers.ofString()).body();
        }
    }
}
