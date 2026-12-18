package de.danoeh.antennapod.net.common;

import androidx.annotation.Nullable;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Layer fork: applies the "User-Agent" setting to feed refreshes, episode
 * downloads, streaming and images. Some hosts insert different ads (or none)
 * depending on the user agent. Modes:
 * <ul>
 * <li>{@code auto} (default): no User-Agent header; if the server answers a GET or
 *     HEAD with an HTTP error or an HTML page, it is sent once more with AntennaPod's.</li>
 * <li>{@code default}: AntennaPod's agent; {@code none}: no header, no retry;
 *     {@code browser}: a desktop Chrome string.</li>
 * </ul>
 * This application interceptor picks the agent and retries; {@link Apply}, a
 * network interceptor, sets or removes the header after OkHttp would have
 * added its own default. Redirects keep the choice (it travels as a request tag).
 * Podcast Index searches keep AntennaPod's agent, which their API requires.
 */
public class UserAgentChoiceInterceptor implements Interceptor {
    public static final String BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36";

    /**
     * The agent a request goes out with.
     */
    public enum Choice { DEFAULT, NONE, BROWSER }

    private final Supplier<String> modeSource;

    public UserAgentChoiceInterceptor() {
        this(UserAgentChoiceInterceptor::mode);
    }

    UserAgentChoiceInterceptor(Supplier<String> modeSource) {
        this.modeSource = modeSource;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (request.url().host().endsWith("podcastindex.org") || request.tag(Choice.class) != null) {
            return chain.proceed(request);
        }
        String mode = modeSource.get();
        Choice first = firstChoice(mode);
        Response response = chain.proceed(request.newBuilder().tag(Choice.class, first).build());
        boolean idempotent = "GET".equals(request.method()) || "HEAD".equals(request.method());
        if (!"auto".equals(mode) || !idempotent
                || !shouldRetry(response.code(), response.header("Content-Type"))) {
            return response;
        }
        response.close();
        return chain.proceed(request.newBuilder().tag(Choice.class, Choice.DEFAULT).build());
    }

    static Choice firstChoice(String mode) {
        switch (mode) {
            case "auto":
            case "none":
                return Choice.NONE;
            case "browser":
                return Choice.BROWSER;
            default:
                return Choice.DEFAULT;
        }
    }

    /**
     * Whether a response to a request without User-Agent looks like a refusal.
     */
    static boolean shouldRetry(int code, @Nullable String contentType) {
        if (code >= 400) {
            return true;
        }
        return code >= 200 && code < 300 && contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith("text/html");
    }

    private static String mode() {
        try {
            return UserPreferences.getUserAgentMode();
        } catch (RuntimeException e) {
            return "auto";
        }
    }

    /**
     * Network interceptor: sets the header the request's {@link Choice} asks for.
     */
    public static class Apply implements Interceptor {
        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();
            Choice choice = request.tag(Choice.class);
            if (choice == Choice.NONE) {
                return chain.proceed(request.newBuilder().removeHeader("User-Agent").build());
            } else if (choice == Choice.BROWSER) {
                return chain.proceed(request.newBuilder().header("User-Agent", BROWSER).build());
            }
            return chain.proceed(request);
        }
    }
}
