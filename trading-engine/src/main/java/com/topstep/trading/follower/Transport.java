package com.topstep.trading.follower;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** One request to the relay. Never retries. */
interface Transport {

    enum Outcome {
        /** Answered with success. */
        OK,
        /** Certainly not carried out: refused by the relay, or never sent. */
        REFUSED,
        /** May or may not have been carried out. */
        UNKNOWN
    }

    record Reply(Outcome outcome, JsonNode body, String note) {
        boolean ok() { return outcome == Outcome.OK; }
    }

    /** @param body JSON text, or null for a read */
    Reply send(String method, String path, String body) throws InterruptedException;

    ObjectMapper JSON = new ObjectMapper();

    final class Http implements Transport {
        private final HttpClient client;
        private final String base;
        private final String key;
        private final Duration timeout;

        Http(String base, String key, Duration timeout) {
            this.base = base;
            this.key = key;
            this.timeout = timeout;
            // The JDK client does not repeat a POST by itself.
            this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(timeout).build();
        }

        @Override
        public Reply send(String method, String path, String body) throws InterruptedException {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> r;
            try {
                r = client.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (ConnectException | HttpConnectTimeoutException e) {
                return new Reply(Outcome.REFUSED, MissingNode.getInstance(), "no connection");
            } catch (IOException e) {
                // Class name only: the message can contain the address.
                return new Reply(Outcome.UNKNOWN, MissingNode.getInstance(), e.getClass().getSimpleName());
            }
            JsonNode json;
            try {
                json = JSON.readTree(r.body());
            } catch (IOException e) {
                json = MissingNode.getInstance();
            }
            int s = r.statusCode();
            Outcome o = s == 200 && json.path("success").asBoolean(false) ? Outcome.OK
                    // 503 is the relay's own kill switch. 408 and every other 5xx can follow a carried-out order.
                    : s >= 400 && s < 500 && s != 408 || s == 503 ? Outcome.REFUSED : Outcome.UNKNOWN;
            return new Reply(o, json, "HTTP " + s);
        }
    }
}
