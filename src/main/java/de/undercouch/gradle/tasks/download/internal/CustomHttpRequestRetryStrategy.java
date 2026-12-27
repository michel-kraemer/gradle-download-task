package de.undercouch.gradle.tasks.download.internal;

import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.TimeValue;
import org.gradle.api.logging.Logger;

import java.io.IOException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;

/**
 * A custom strategy that logs every retry attempt and retries requests on any
 * exception but {@link UnknownHostException}. The number of failed attempts is
 * also stored in the HTTP context so that retries performed outside of the
 * HTTP client (for example when the response body times out) share the same
 * retry budget.
 * @author Michel Kraemer
 */
public class CustomHttpRequestRetryStrategy extends DefaultHttpRequestRetryStrategy {
    /**
     * The name of the context attribute that holds the number of failed
     * request attempts so far
     */
    public static final String ATTEMPTS_ATTRIBUTE =
            "de.undercouch.gradle.tasks.download.attempts";

    private final Logger logger;
    private final boolean quiet;
    private final int maxRetries;

    public CustomHttpRequestRetryStrategy(final int maxRetries,
            final TimeValue defaultRetryInterval, Logger logger, boolean quiet) {
        super(maxRetries, defaultRetryInterval,
                Collections.singletonList(UnknownHostException.class),
                Arrays.asList(HttpStatus.SC_TOO_MANY_REQUESTS,
                        HttpStatus.SC_SERVICE_UNAVAILABLE));
        this.logger = logger;
        this.quiet = quiet;
        this.maxRetries = maxRetries;
    }

    /**
     * Get the number of failed request attempts stored in the given context
     * @param context the HTTP context (may be <code>null</code>)
     * @return the number of failed attempts so far (0 if none)
     */
    public static int getAttempts(HttpContext context) {
        if (context == null) {
            return 0;
        }
        Object value = context.getAttribute(ATTEMPTS_ATTRIBUTE);
        if (value instanceof Integer) {
            return (Integer)value;
        }
        return 0;
    }

    /**
     * Store the number of failed request attempts in the given context
     * @param context the HTTP context (may be <code>null</code>)
     * @param attempts the number of failed attempts so far
     */
    public static void setAttempts(HttpContext context, int attempts) {
        if (context != null) {
            context.setAttribute(ATTEMPTS_ATTRIBUTE, attempts);
        }
    }

    /**
     * Log a retry attempt
     * @param logger the logger to write to
     * @param quiet whether log messages should be suppressed
     * @param maxRetries the maximum number of retries
     * @param execCount the number of the failed attempt
     */
    public static void logRetry(Logger logger, boolean quiet, int maxRetries,
            int execCount) {
        if (!quiet) {
            logger.warn("Request attempt " + execCount + "/" + maxRetries +
                    " failed. Retrying ...");
        }
    }

    private void logRetry(int execCount) {
        logRetry(logger, quiet, maxRetries, execCount);
    }

    @Override
    public boolean retryRequest(HttpResponse response, int execCount, HttpContext context) {
        int attempt = getAttempts(context) + 1;
        boolean res = super.retryRequest(response, attempt, context);
        if (res) {
            setAttempts(context, attempt);
            logRetry(attempt);
            logger.debug("Status code: " + response.getCode());
            logger.debug("Status message: " + response.getReasonPhrase());
        }
        return res;
    }

    @Override
    public boolean retryRequest(HttpRequest request, IOException exception,
            int execCount, HttpContext context) {
        int attempt = getAttempts(context) + 1;
        boolean res = super.retryRequest(request, exception, attempt, context);
        if (res) {
            setAttempts(context, attempt);
            logRetry(attempt);
            logger.debug("Request attempt failed", exception);
        }
        return res;
    }
}
