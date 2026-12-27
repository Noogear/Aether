package com.aether.sky.app.i18n;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.concurrent.CompletionException;

/** Delivers localized command feedback and error messages. */
public final class SkyFeedback {
    private final SkyService sky;
    private final SkyLabels labels;
    private final Logger logger;

    public SkyFeedback(SkyService sky, SkyLabels labels, Logger logger) {
        this.sky = sky;
        this.labels = labels;
        this.logger = logger;
    }

    public String displayName(UUID id) {
        String cached = sky.playerName(id);
        return cached != null ? cached : id.toString().substring(0, 8);
    }

    public Component link(Component text, String branch, String args) {
        return sky.message("link", text).colorIfAbsent(NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(sky.commands().command(branch, args)));
    }

    public @Nullable Void failure(CommandSender sender, Throwable ex) {
        sender.sendMessage(errorMessage(sender, ex));
        return null;
    }

    public Component errorMessage(CommandSender sender, Throwable ex) {
        while (ex instanceof CompletionException && ex.getCause() != null) ex = ex.getCause();
        boolean known = ex instanceof IllegalArgumentException || ex instanceof SkyProblem;
        if (!known && !(ex instanceof java.util.concurrent.CancellationException)) logger.error("Sky operation failed", ex);
        Player viewer = sender instanceof Player p ? p : null;
        Component detail;
        if (ex instanceof SkyProblem problem) {
            var args = problem.values();
            if (problem.key().equals("errors.denied")) args[0] = labels.flagLabel(viewer, (String) args[0]);
            detail = sky.message(problem.key(), args);
        } else {
            detail = sky.message(known ? "errors.invalid" : "errors.failed");
        }
        Component message = sky.message("error", detail).colorIfAbsent(NamedTextColor.RED);
        if (viewer != null) {
            message = message.append(link(sky.message("help"), "help", ""));
        }
        return message;
    }
}
