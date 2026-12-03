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
package io.cryostat.util;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import io.quarkus.websockets.next.BasicWebSocketConnector;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.vertx.core.json.JsonObject;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.jboss.logging.Logger;

public class WebSocketTestClient {

    private static final Logger logger = Logger.getLogger(WebSocketTestClient.class);

    private final URI wsUri;
    private final BasicWebSocketConnector connector;
    private WebSocketClientConnection connection;

    private final List<JsonObject> messageHistory = new CopyOnWriteArrayList<>();
    private final Lock lock = new ReentrantLock();
    private final Condition newMessageCondition = lock.newCondition();

    public WebSocketTestClient(URI wsUri, BasicWebSocketConnector connector) {
        this.wsUri = wsUri;
        this.connector = connector;
    }

    @Retry(
            delay = 6000,
            maxRetries = 5,
            retryOn = {
                InterruptedIOException.class,
                ExecutionException.class,
                ConnectException.class,
                TimeoutException.class,
                IllegalStateException.class,
                IOException.class
            })
    public void connect() throws IOException, TimeoutException, InterruptedException {
        if (connection != null && connection.isOpen()) {
            logger.warn("WebSocket already connected");
            return;
        }
        connection =
                connector
                        .baseUri(wsUri)
                        .onBinaryMessage((conn, buf) -> onMessage(new JsonObject(buf)))
                        .onTextMessage((conn, msg) -> onMessage(new JsonObject(msg)))
                        .connectAndAwait();
        awaitFullyConnected(Duration.ofSeconds(5));
        logger.infov("WebSocket connected to {0}", wsUri);
    }

    private void onMessage(JsonObject obj) {
        logger.infov("WebSocket message received: {0}", obj.encodePrettily());
        lock.lock();
        try {
            messageHistory.add(obj);
            newMessageCondition.signalAll();
        } finally {
            logger.infov("WebSocketTestClient history: {0}", messageHistory);
            lock.unlock();
        }
    }

    public void clearMessages() {
        lock.lock();
        try {
            int cleared = messageHistory.size();
            messageHistory.clear();
            logger.debugv("Cleared {0} messages from WebSocket history", cleared);
        } finally {
            lock.unlock();
        }
    }

    public void disconnect() throws IOException {
        if (connection != null && connection.isOpen()) {
            connection.close();
            logger.info("WebSocket disconnected");
        }
        connection = null;
        clearMessages();
    }

    public boolean isConnected() {
        return connection != null && connection.isOpen();
    }

    /**
     * Wait for the WebSocket connection to be fully established and ready to receive messages.
     *
     * @param timeout The maximum time to wait for connection readiness
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws TimeoutException if the connection is not ready within the timeout
     */
    public void awaitFullyConnected(Duration timeout)
            throws InterruptedException, TimeoutException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();

        // Wait for connection to be established
        while (!isConnected() && System.nanoTime() < deadlineNanos) {
            lock.lock();
            try {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                newMessageCondition.await(50, TimeUnit.MILLISECONDS);
            } finally {
                lock.unlock();
            }
        }

        if (!isConnected()) {
            throw new TimeoutException("WebSocket not connected within " + timeout);
        }

        if (connection == null || !connection.isOpen()) {
            throw new IllegalStateException("WebSocket session is not properly initialized");
        }

        logger.info("WebSocket fully connected and ready");
    }

    /**
     * Wait for a WebSocket notification with the specified category.
     *
     * @param category The notification category to wait for
     * @return The notification as a JsonObject
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws TimeoutException if the timeout is exceeded
     */
    public JsonObject expectNotification(String category)
            throws InterruptedException, TimeoutException {
        return expectNotification(category, Duration.ofSeconds(30), v -> true);
    }

    /**
     * Wait for a WebSocket notification with the specified category and timeout.
     *
     * @param category The notification category to wait for
     * @param timeout The maximum time to wait
     * @return The notification as a JsonObject
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws TimeoutException if the timeout is exceeded
     */
    public JsonObject expectNotification(String category, Duration timeout)
            throws InterruptedException, TimeoutException {
        return expectNotification(category, timeout, v -> true);
    }

    /**
     * Wait for a WebSocket notification with the specified category and predicate.
     *
     * @param category The notification category to wait for
     * @param predicate Additional filter for the notification
     * @return The notification as a JsonObject
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws TimeoutException if the timeout is exceeded
     */
    public JsonObject expectNotification(String category, Predicate<JsonObject> predicate)
            throws InterruptedException, TimeoutException {
        return expectNotification(category, Duration.ofSeconds(30), predicate);
    }

    /**
     * Wait for a WebSocket notification matching the specified category and predicate. This method
     * checks both historical messages (already received) and waits for future messages until the
     * timeout expires.
     *
     * @param category The notification category to wait for
     * @param timeout The maximum time to wait
     * @param predicate Additional filter for the notification
     * @return The matching notification as a JsonObject
     * @throws InterruptedException if the thread is interrupted while waiting
     * @throws TimeoutException if the timeout is exceeded without finding a match
     */
    public JsonObject expectNotification(
            String category, Duration timeout, Predicate<JsonObject> predicate)
            throws InterruptedException, TimeoutException {

        if (!isConnected()) {
            throw new IllegalStateException(
                    "WebSocket not connected. Call connect() in @BeforeAll before using this"
                            + " method.");
        }

        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        logger.infov(
                "Waiting up to {0} for WebSocket notification with category={1}",
                timeout, category);

        lock.lock();
        try {
            int lastCheckedIndex = 0;

            if (!messageHistory.isEmpty()) {
                logger.infov(
                        "Message history contains {0} messages before search:",
                        messageHistory.size());
                for (int i = 0; i < messageHistory.size(); i++) {
                    JsonObject msg = messageHistory.get(i);
                    String msgCategory = msg.getJsonObject("meta").getString("category");
                    logger.infov("  [{0}] category={1}", i, msgCategory);
                }
            } else {
                logger.info("Message history is empty, waiting for new messages");
            }

            while (true) {
                for (int i = lastCheckedIndex; i < messageHistory.size(); i++) {
                    JsonObject obj = messageHistory.get(i);

                    String msgCategory = obj.getJsonObject("meta").getString("category");
                    if (category.equals(msgCategory) && predicate.test(obj)) {
                        logger.infov(
                                "Found and consuming matching notification at index {0} for"
                                        + " category={1}",
                                i, category);
                        messageHistory.remove(i);
                        logger.infov(
                                "Message history now contains {0} messages after consumption",
                                messageHistory.size());
                        return obj;
                    }
                }

                lastCheckedIndex = messageHistory.size();

                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }

                newMessageCondition.await(remainingNanos, TimeUnit.NANOSECONDS);
            }

            logger.warnv(
                    "Timeout waiting for category={0}. Message history contains {1} unconsumed"
                            + " messages:",
                    category, messageHistory.size());
            for (int i = 0; i < messageHistory.size(); i++) {
                JsonObject msg = messageHistory.get(i);
                String msgCategory = msg.getJsonObject("meta").getString("category");
                logger.warnv("  [{0}] category={1}", i, msgCategory);
            }
        } finally {
            lock.unlock();
        }

        throw new TimeoutException(
                String.format(
                        "Timeout waiting for WebSocket notification: category=%s, timeout=%s",
                        category, timeout));
    }
}
