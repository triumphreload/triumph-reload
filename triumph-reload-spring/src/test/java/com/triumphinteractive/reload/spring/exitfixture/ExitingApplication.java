package com.triumphinteractive.reload.spring.exitfixture;

import com.triumphinteractive.reload.spring.ReactiveRestartProbe;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/** An application whose {@code main} gives up the second time it runs, before or while Spring Boot starts. */
@SpringBootConfiguration
public class ExitingApplication {
    private static final String STARTED = "triumph.test.exiting.started";
    private static ConfigurableApplicationContext first;

    public static void main(final String[] args) {
        final String when = System.getProperty(STARTED);
        if ("before-boot".equals(when)) {
            System.out.println("PROBE exiting");
            System.exit(3);
        }
        final SpringApplication application = new SpringApplication(ExitingApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        if ("while-starting".equals(when)) {
            application.addInitializers(context -> {
                System.out.println("PROBE exiting");
                System.exit(3);
            });
        }
        first = application.run(args);
    }

    /** Runs in a JVM of its own, because the exit ends it. */
    public static final class Probe {
        public static void main(final String[] args) throws Exception {
            final Path directory = Path.of(args[0]);
            final Path source = directory.resolve("src/main/resources/application.properties");
            final Path output = directory.resolve("build/resources/main/application.properties");
            Files.createDirectories(source.getParent());
            Files.createDirectories(output.getParent());
            Files.createDirectories(directory.resolve("build/classes/java/main"));
            Files.writeString(source, "greeting=one\n");
            Files.writeString(output, "greeting=one\n");
            final String[] arguments = {"--spring.main.banner-mode=off"};
            ExitingApplication.main(arguments);
            final var engine = ReactiveRestartProbe.attach(
                first, directory, ExitingApplication.class.getName(), arguments);
            System.setProperty(STARTED, args[1]);
            Files.writeString(source, "greeting=two\n");
            System.out.println("PROBE applied=" + engine.reloadNow(List.of(source)).applied());
            // Only the exit of the application may end this JVM.
            Thread.sleep(Long.MAX_VALUE);
        }
    }
}
