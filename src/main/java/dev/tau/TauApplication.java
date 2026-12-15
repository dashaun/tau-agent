package dev.tau;

import dev.tau.cli.TauCliOptions;
import dev.tau.nativehints.TauRuntimeHints;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ImportRuntimeHints;

/**
 * Entry point for Tau (`tau`), a terminal-based AI coding agent.
 */
@SpringBootApplication
@ImportRuntimeHints(TauRuntimeHints.class)
public class TauApplication {

    public static void main(String[] args) {
        if (TauCliOptions.handleImmediateFlags(args, System.out)) {
            return;
        }
        ConfigurableApplicationContext context = SpringApplication.run(TauApplication.class, args);
        System.exit(SpringApplication.exit(context));
    }
}
