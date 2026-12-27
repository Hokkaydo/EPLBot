package com.github.hokkaydo.eplbot.module.menu;

import com.github.hokkaydo.eplbot.Main;
import com.github.hokkaydo.eplbot.MessageUtil;
import com.github.hokkaydo.eplbot.Strings;
import com.github.hokkaydo.eplbot.configuration.Config;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import org.jsoup.Jsoup;

import java.io.IOException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Posts the menu of the week in the menu channel, from Monday at midnight.
 * <br>
 * If the menu is not published yet, a waiting message is sent instead, then edited to hold the menu once it is
 * available. The progress is kept in the guild state, so that a restart neither loses nor repeats a message.
 * */
public class MenuSender implements MenuRetriever {

    private static final String MENU_URL = "https://uclouvain.be/fr/resto-u/le-sablon-self";
    private static final int TIMEOUT_MILLIS = 10_000;
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final int CHECK_PERIOD_MINUTES = 15;

    private static final String WEEK_KEY = "MENU_LAST_WEEK";
    private static final String WAITING_MESSAGE_KEY = "MENU_WAITING_MESSAGE_ID";
    private static final String LAST_URL_KEY = "MENU_LAST_URL";

    private final Long guildId;
    private ScheduledExecutorService scheduler;
    private String lastError;

    MenuSender(Long guildId)  {
        this.guildId = guildId;
    }

    public void start() {
        stop();
        scheduler = Executors.newSingleThreadScheduledExecutor();
        // First check right away, to catch up on what was missed while the bot was down
        scheduler.execute(this::run);
        scheduler.scheduleAtFixedRate(this::run, delayUntilNextCheck(), Duration.ofMinutes(CHECK_PERIOD_MINUTES).toMillis(), TimeUnit.MILLISECONDS);
    }

    public void stop() {
        if (scheduler != null) scheduler.shutdown();
        scheduler = null;
    }

    /**
     * Aligns the checks on the clock (00:00, 00:15...), a few seconds late so that Monday's first one is never on Sunday
     * */
    private static long delayUntilNextCheck() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = now.truncatedTo(ChronoUnit.HOURS)
                                     .plusMinutes((now.getMinute() / CHECK_PERIOD_MINUTES + 1L) * CHECK_PERIOD_MINUTES)
                                     .plusSeconds(5);
        return Duration.between(now, next).toMillis();
    }

    private void run() {
        // An exception escaping a scheduleAtFixedRate task silently cancels all its future runs
        try {
            check(LocalDate.now());
        } catch (RuntimeException e) {
            Main.LOGGER.error("[Menu] Error while checking the menu", e);
        }
    }

    void check(LocalDate today) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        boolean weekStarted = monday.toString().equals(Config.<String>getGuildState(guildId, WEEK_KEY));
        String waitingMessageId = Config.getGuildState(guildId, WAITING_MESSAGE_KEY);
        if (weekStarted && waitingMessageId.isBlank()) return;
        // The restaurant is closed on weekends: no need to start a week that is already over
        if (!weekStarted && today.getDayOfWeek().getValue() > DayOfWeek.FRIDAY.getValue()) return;

        Optional<GuildMessageChannel> channel = getChannel();
        if (channel.isEmpty()) return;

        String lastUrl = Config.getGuildState(guildId, LAST_URL_KEY);
        Optional<MenuImage> displayed = findImage(today);
        // Without any known menu, remember the displayed one to be able to notice when it changes
        if (lastUrl.isBlank()) displayed.ifPresent(i -> Config.updateValue(guildId, LAST_URL_KEY, i.url()));
        Optional<MenuImage> image = displayed.filter(i -> i.isForWeek(monday, lastUrl));
        Optional<byte[]> menu = image.flatMap(this::download);
        if (menu.isPresent()) {
            if (weekStarted) replaceWaitingMessage(channel.get(), waitingMessageId, menu.get());
            else sendMenu(channel.get(), menu.get());
            Config.updateValue(guildId, LAST_URL_KEY, image.get().url());
            Config.updateValue(guildId, WAITING_MESSAGE_KEY, "");
        } else if (!weekStarted) {
            String id = channel.get().sendMessage(Strings.getString("menu.not_published")).complete().getId();
            Config.updateValue(guildId, WAITING_MESSAGE_KEY, id);
        }
        Config.updateValue(guildId, WEEK_KEY, monday.toString());
    }

    private void sendMenu(GuildMessageChannel channel, byte[] menu) {
        channel.sendFiles(toUpload(menu)).complete();
    }

    private void replaceWaitingMessage(GuildMessageChannel channel, String messageId, byte[] menu) {
        try {
            channel.editMessageById(messageId, new MessageEditBuilder().setContent("").setFiles(toUpload(menu)).build()).complete();
        } catch (ErrorResponseException e) {
            // The message was deleted, or the menu channel changed since
            if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) throw e;
            sendMenu(channel, menu);
        }
    }

    static FileUpload toUpload(byte[] menu) {
        return FileUpload.fromData(menu, "menu.png");
    }

    private Optional<GuildMessageChannel> getChannel() {
        Guild guild = Main.getJDA().getGuildById(guildId);
        if (guild == null) return Optional.empty();
        String channelId = Config.getGuildVariable(guildId, "MENU_CHANNEL_ID");
        GuildMessageChannel channel;
        try {
            channel = channelId.isBlank() ? null : guild.getChannelById(GuildMessageChannel.class, channelId);
        } catch (NumberFormatException e) {
            channel = null;
        }
        if (channel == null) {
            reportError(Strings.getString("menu.channel_not_setup"));
            return Optional.empty();
        }
        if (!channel.canTalk() || !guild.getSelfMember().hasPermission(channel, Permission.MESSAGE_ATTACH_FILES)) {
            reportError(Strings.getString("menu.channel_no_permission").formatted(channel.getAsMention()));
            return Optional.empty();
        }
        lastError = null;
        return Optional.of(channel);
    }

    /**
     * Sends an error to the admin channel, only once per distinct error to avoid spamming it at every check
     * */
    private void reportError(String message) {
        if (message.equals(lastError)) return;
        lastError = message;
        MessageUtil.sendAdminMessage(message, guildId);
    }

    @Override
    public Optional<byte[]> retrieveMenu() {
        return findImage(LocalDate.now()).flatMap(this::download);
    }

    Optional<MenuImage> findImage(LocalDate today) {
        try {
            return MenuImage.find(Jsoup.connect(MENU_URL).timeout(TIMEOUT_MILLIS).get(), today);
        } catch (IOException e) {
            Main.LOGGER.warn("[Menu] Could not read the menu page", e);
            return Optional.empty();
        }
    }

    Optional<byte[]> download(MenuImage image) {
        try {
            return Optional.of(Jsoup.connect(image.url()).timeout(TIMEOUT_MILLIS).maxBodySize(MAX_IMAGE_BYTES).ignoreContentType(true).execute().bodyAsBytes());
        } catch (IOException e) {
            Main.LOGGER.warn("[Menu] Could not download the menu image", e);
            return Optional.empty();
        }
    }

}
