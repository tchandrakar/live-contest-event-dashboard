package com.contest.leaderboard.util;

import com.contest.leaderboard.exception.LeaderboardException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.io.InputStream;

/** The one shared, thread-safe ObjectMapper for the HTTP layer. */
public final class Json {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            // Instants must go out as ISO-8601 strings ("2026-08-12T10:00:00Z"): that is what
            // the wire contract quotes and what the browser UI parses. Epoch numbers would
            // also lose the trailing-Z framing the clients match on.
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            // An unrecognised field is not a client error. The score request deliberately
            // accepts both "attemptTime" and its "submittedAt" alias, so a client sending
            // the other name - or a field from a newer schema - must not get a 400.
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Json() {
    }

    public static byte[] write(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            // Every response type is ours, so a serialisation failure is our bug, not the
            // caller's: let it escape unchecked and become a 500 rather than a false 400.
            throw new IllegalStateException("failed to serialise " + value.getClass().getName(), e);
        }
    }

    public static <T> T read(byte[] body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (IOException e) {
            throw malformed(e);
        }
    }

    public static <T> T read(InputStream body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (IOException e) {
            throw malformed(e);
        }
    }

    /** A body we cannot parse is the caller's mistake, so it maps to 400 INVALID_SUBMISSION, never 500. */
    private static LeaderboardException malformed(IOException cause) {
        // Jackson appends the source snippet and line/column after a newline; keep only the
        // first line so we never echo the caller's payload back in the error envelope.
        var raw = cause.getMessage();
        var detail = raw == null ? cause.getClass().getSimpleName() : raw.split("\\R", 2)[0];
        return LeaderboardException.invalid("malformed JSON body: " + detail);
    }
}
