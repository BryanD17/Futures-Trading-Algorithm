package com.topstep.trading.execution;

import com.topstep.trading.event.EngineTelemetry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The broker ids of every order this program sent, one per line in a file, so that it still knows them after a restart.
 * An execution of any other order was made by hand. Only a label hangs on it: the profit counts whoever made it.
 */
public final class OwnOrders {

    private final Path file;
    private final Set<String> ids = ConcurrentHashMap.newKeySet();

    public OwnOrders(Path file) {
        this.file = file;
        try {
            if (Files.exists(file)) for (String line : Files.readAllLines(file)) if (!line.isBlank()) ids.add(line.trim());
        } catch (IOException e) {
            EngineTelemetry.error("OwnOrders.load", e);
            System.err.println("[ACCOUNT] WARNING cannot read " + file + ": older trades of the bot will be shown as made by hand");
        }
    }

    public synchronized void add(String orderId) {
        if (orderId == null || orderId.isBlank() || !ids.add(orderId)) return;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, orderId + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            EngineTelemetry.error("OwnOrders.add", e);
        }
    }

    public boolean contains(String orderId) { return orderId != null && ids.contains(orderId); }
}
