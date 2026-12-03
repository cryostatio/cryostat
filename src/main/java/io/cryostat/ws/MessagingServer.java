/*
 * Copyright The Cryostat Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.cryostat.ws;

import java.time.Duration;
import java.util.Map;

import io.cryostat.ConfigProperties;

import io.quarkus.vertx.ConsumeEvent;
import io.quarkus.websockets.next.CloseReason;
import io.quarkus.websockets.next.HandshakeRequest;
import io.quarkus.websockets.next.OnBinaryMessage;
import io.quarkus.websockets.next.OnClose;
import io.quarkus.websockets.next.OnError;
import io.quarkus.websockets.next.OnOpen;
import io.quarkus.websockets.next.OnTextMessage;
import io.quarkus.websockets.next.OpenConnections;
import io.quarkus.websockets.next.WebSocket;
import io.quarkus.websockets.next.WebSocketConnection;
import io.vertx.core.buffer.Buffer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Implements a WebSocket-based notifications channel. Cryostat uses this notifications channel to
 * emit updates about work being done. Many of these notifications will correspond 1:1 with HTTP API
 * responses, but not all. The Cryostat Web graphical UI client uses these notifications to update
 * its graphical state responsively. Other clients can mostly ignore WebSocket notifications and use
 * HTTP API responses alone, except in the case of long-running async jobs where the HTTP API
 * response may initially be a Job UUID which will later be included in a WebSocket notification
 * indicating job completion.
 *
 * @see io.cryostat.recordings.LongRunningRequestGenerator
 * @see io.cryostat.reports.Reports
 */
@ApplicationScoped
@WebSocket(path = MessagingServer.PATH)
public class MessagingServer {

    public static final String PATH = "/api/notifications";
    private static final String CLIENT_ACTIVITY_CATEGORY = "WsClientActivity";

    @ConfigProperty(name = ConfigProperties.WEBSOCKET_SEND_TIMEOUT)
    Duration websocketSendTimeout;

    @Inject OpenConnections connections;
    @Inject ObjectMapper mapper;
    @Inject Logger logger;

    @OnOpen
    public void onOpen(WebSocketConnection connection, HandshakeRequest handshake)
            throws InterruptedException {
        logger.debugv("Adding connection {0} from {1}", connection.id(), handshake.remoteAddress());
        broadcast(new Notification(CLIENT_ACTIVITY_CATEGORY, Map.of(connection.id(), "connected")));
    }

    @OnClose
    public void onClose(WebSocketConnection connection, CloseReason reason)
            throws InterruptedException {
        logger.debugv("Removing connection {0}: {1}", connection.id(), reason.getMessage());
        broadcast(
                new Notification(
                        CLIENT_ACTIVITY_CATEGORY, Map.of(connection.id(), "disconnected")));
    }

    @OnError
    public void onError(WebSocketConnection connection, Throwable throwable)
            throws InterruptedException {
        logger.error("WebSocketConnection error", throwable);
        logger.debugv("Closing connection {0}", connection.id());
        connection.closeAndAwait();
        broadcast(
                new Notification(
                        CLIENT_ACTIVITY_CATEGORY, Map.of(connection.id(), "disconnected")));
    }

    @OnTextMessage
    public void onTextMessage(WebSocketConnection connection, String message) {
        logger.debugv("{0} text message received: \"{1}\"", connection.id(), message);
    }

    @OnBinaryMessage
    public void onBinaryMessage(WebSocketConnection connection, Buffer buf) {
        logger.debugv("{0} binary message received: \"{1}\"", connection.id(), buf.toJson());
    }

    @ConsumeEvent(blocking = true, ordered = true)
    void broadcast(Notification notification) {
        var map =
                Map.of(
                        "meta",
                        Map.of("category", notification.category()),
                        "message",
                        notification.message());
        String json;
        try {
            json = mapper.writeValueAsString(map);
        } catch (JacksonException e) {
            logger.errorv(e, "Unable to serialize message to JSON: {0}", notification);
            return;
        }
        logger.debugv("Broadcasting: {0}", json);
        connections.forEach(
                conn ->
                        conn.sendText(json)
                                .ifNoItem()
                                .after(websocketSendTimeout)
                                .fail()
                                .subscribe()
                                .with(_ -> {}, logger::warn));
    }
}
