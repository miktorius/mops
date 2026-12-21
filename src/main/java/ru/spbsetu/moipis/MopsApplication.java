package ru.spbsetu.moipis;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;
import ru.spbsetu.moipis.process.AuditLog;
import ru.spbsetu.moipis.process.ProcessEngine;
import ru.spbsetu.moipis.process.ProcessService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

@SpringBootApplication
public class MopsApplication {
    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--replay")) {
            if (args.length != 4) throw new IllegalArgumentException("--replay MODEL COMMANDS LOG_DIRECTORY");
            replay(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            return;
        }
        SpringApplication.run(MopsApplication.class, args);
    }

    static void replay(Path model, Path commands, Path directory) throws IOException {
        var catalog = new Catalog(ProcessConfiguration.read(Files.readString(model)));
        var engine = new ProcessEngine(catalog);
        Path log = Files.createTempFile(Files.createDirectories(directory), "replay-", ".jsonl");
        System.out.println("Audit: " + log);
        try (var audit = new AuditLog.JsonLines(log); var input = Files.newBufferedReader(commands)) {
            var service = new ProcessService(engine, entry -> {
                audit.write(entry);
                printStep(entry);
                if (!entry.result().equals("accepted")) {
                    throw new IllegalStateException(entry.object() + ": " + entry.reason());
                }
            });
            for (String line; (line = input.readLine()) != null; ) {
                if (!line.isBlank()) service.sendJson(line);
            }
        }
    }

    private static void printStep(ProcessService.Result entry) {
        String trigger = entry.event() == null ? entry.kind() : entry.event().event();
        if (entry.command() instanceof Map<?, ?> command) {
            trigger = String.valueOf(command.containsKey("action") ? command.get("action") : command.get("type"));
        }
        var values = new StringBuilder();
        for (var change : entry.changes()) {
            values.append(" | ").append(change.parameter()).append(" ")
                    .append(change.before()).append(" -> ").append(change.after());
        }
        System.out.printf("%s %s %s | %s -> %s%s | %s%n", entry.kind(), entry.object(), trigger,
                entry.stateBefore(), entry.stateAfter(), values, entry.result());
    }
}
