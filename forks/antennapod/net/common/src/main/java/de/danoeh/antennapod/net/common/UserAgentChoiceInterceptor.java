package de.danoeh.antennapod.net.common;

import de.danoeh.antennapod.storage.preferences.UserPreferences;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;

/**
 * Layer fork: applies the "User-Agent" setting (AntennaPod default, none, or a
 * desktop browser) to feed refreshes, episode downloads and images. Some hosts
 * insert different ads depending on the user agent. Installed as a network
 * interceptor so it runs after OkHttp would add its own default header.
 * Podcast Index searches keep AntennaPod's agent, which their API requires.
 */
public class UserAgentChoiceInterceptor implements Interceptor {
    public static final String BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36";

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (request.url().host().endsWith("podcastindex.org")) {
            return chain.proceed(request);
        }
        switch (mode()) {
            case "none":
                return chain.proceed(request.newBuilder().removeHeader("User-Agent").build());
            case "browser":
                return chain.proceed(request.newBuilder().header("User-Agent", BROWSER).build());
            default:
                return chain.proceed(request);
        }
    }

    private static String mode() {
        try {
            return UserPreferences.getUserAgentMode();
        } catch (RuntimeException e) {
            return "default";
        }
    }
}
