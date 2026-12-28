package com.github.hokkaydo.eplbot.module.menu;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A menu image found on the restaurant page.
 * <br>
 * The file name usually holds the first day of the menu's week, as DDMMYY or DDMM (e.g. {@code 180526.jpeg},
 * {@code 2112 sablon.jpeg}). It is the only machine-readable hint of the week a menu is for.
 * @param url the url of the image
 * @param date the date found in the file name, empty if there is none
 * */
record MenuImage(String url, Optional<LocalDate> date) {

    private static final String IMAGE_PATH = "cms-editors-resto-u/";
    // Menus are 1924 px wide, the other images of the page (e.g. a QR code) are much smaller
    private static final int MIN_WIDTH = 500;
    private static final Pattern DATE_PATTERN = Pattern.compile("(?<!\\d)(\\d{2})(\\d{2})(\\d{2})?(?!\\d)");

    /**
     * Finds the menu among the images of the page: the most recent dated one, or else the last one of the page.
     * @param page the restaurant page
     * @param today the current date, used to guess the year when the file name has none
     * */
    static Optional<MenuImage> find(Document page, LocalDate today) {
        List<MenuImage> images = page.select("img").stream()
                                         .filter(MenuImage::isLargeEnough)
                                         .map(element -> element.absUrl("src"))
                                         .filter(url -> url.contains(IMAGE_PATH))
                                         .map(url -> new MenuImage(url, parseDate(url, today)))
                                         .toList();
        return images.stream()
                       .filter(image -> image.date().isPresent())
                       .max(Comparator.comparing(image -> image.date().orElseThrow()))
                       .or(() -> images.isEmpty() ? Optional.empty() : Optional.of(images.getLast()));
    }

    /**
     * @param monday the first day of the week
     * @param lastPostedUrl the url of the last posted menu, blank if unknown
     * @return true if this menu is for the given week. Without a date, a menu is assumed to be
     * for that week if it is not the last posted one
     * */
    boolean isForWeek(LocalDate monday, String lastPostedUrl) {
        return date.map(d -> !d.isBefore(monday) && d.isBefore(monday.plusWeeks(1)))
                       .orElseGet(() -> !lastPostedUrl.isBlank() && !url.equals(lastPostedUrl));
    }

    private static boolean isLargeEnough(Element element) {
        String width = element.attr("width");
        return !width.matches("\\d{1,6}") || Integer.parseInt(width) >= MIN_WIDTH;
    }

    private static Optional<LocalDate> parseDate(String url, LocalDate today) {
        String path = url.split("\\?")[0];
        String fileName = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), StandardCharsets.UTF_8);
        Matcher matcher = DATE_PATTERN.matcher(fileName);
        if (!matcher.find()) return Optional.empty();
        int day = Integer.parseInt(matcher.group(1));
        int month = Integer.parseInt(matcher.group(2));
        try {
            if (matcher.group(3) != null)
                return Optional.of(LocalDate.of(2000 + Integer.parseInt(matcher.group(3)), month, day));
            // Without a year, take the closest date: in late December, "0401" is next year's
            return Stream.of(-1, 0, 1)
                           .map(offset -> LocalDate.of(today.getYear(), month, 1).plusYears(offset).plusDays(day - 1L))
                           .min(Comparator.comparingLong(d -> Math.abs(ChronoUnit.DAYS.between(today, d))));
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

}
