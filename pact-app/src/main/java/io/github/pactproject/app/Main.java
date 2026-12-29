package io.github.pactproject.app;

import io.github.pactproject.api.DiagnosticSanitizer;
import java.nio.file.Path;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main
{
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main()
    {
    }

    public static void main(String[] args)
    {
        if (args.length > 0 && args[0].equals("pact-preview")) {
            int status = new PreviewCommand().run(Arrays.copyOfRange(args, 1, args.length), System.out, System.err);
            if (status != 0) {
                System.exit(status);
            }
            return;
        }
        if (args.length > 0 && args[0].equals("pact-preview-serve")) {
            int status = PreviewHttpServer.run(Arrays.copyOfRange(args, 1, args.length), System.err);
            if (status != 0) {
                System.exit(status);
            }
            return;
        }

        if (args.length != 2) {
            System.err.println(
                    "Usage: pact-app <config> <plugins-directory>\n" + PreviewCommand.USAGE
                            + "\n" + PreviewHttpServer.USAGE
            );
            System.exit(2);
        }

        Path configPath = Path.of(args[0]);
        Path pluginsDirectory = Path.of(args[1]);

        PactApplication application;
        try {
            application = PactApplication.create(
                    configPath,
                    pluginsDirectory
            );
        }
        catch (Exception e) {
            log.error("PACT failed during initialization reason={}", reason(e));
            System.exit(1);
            return;
        }

        Runtime.getRuntime().addShutdownHook(
                new Thread(
                        () -> closeApplication(application),
                        "pact-shutdown"
                )
        );
        try (application) {
            application.run();
        }
        catch (Exception e) {
            log.error("PACT failed during execution reason={}", reason(e));
            System.exit(1);
        }
    }

    private static String reason(Exception failure)
    {
        return failure instanceof PactApplicationException
                ? DiagnosticSanitizer.redact(failure.getMessage()) : failure.getClass().getName();
    }

    private static void closeApplication(PactApplication application)
    {
        try {
            application.close();
        }
        catch (Exception e) {
            log.warn("Failed to close PACT cleanly reason={}", reason(e));
        }
    }
}
