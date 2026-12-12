import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ChatServer accepts client connections and runs each one on its own threads.
 *
 * Key features:
 * - One reader thread and one writer thread per client
 * - Non-blocking broadcast: each client has a bounded outbox, so a slow
 *   client is disconnected instead of stalling everyone else
 * - Thread-safe user management with re-entry support
 * - Idempotent, graceful shutdown
 *
 * @author Ashok Kumar
 * @version 1.1
 */
public class ChatServer {

    private static final long SHUTDOWN_FLUSH_TIMEOUT_MS = 1_000;

    private final UserManager userManager = new UserManager();

    // Held only while enqueueing a broadcast (never while doing socket I/O),
    // so every client sees broadcasts in the same order.
    private final Object broadcastLock = new Object();

    private final int port;
    private final AtomicInteger totalConnections = new AtomicInteger();
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile boolean isRunning;

    /**
     * @param port The port number to listen on
     */
    public ChatServer(int port) {
        this.port = port;
    }

    /**
     * Start the chat server. Blocks until the server is stopped.
     */
    public void start() {
        try {
            serverSocket = new ServerSocket(port);
            isRunning = true;

            System.out.println("=".repeat(50));
            System.out.println("Chat Server Started Successfully!");
            System.out.println("Listening on port: " + port);
            System.out.println("=".repeat(50));

            while (isRunning) {
                Socket clientSocket;
                try {
                    clientSocket = serverSocket.accept();
                } catch (IOException e) {
                    if (isRunning) {
                        System.err.println("Error accepting client connection: " + e.getMessage());
                    }
                    continue;
                }

                int connectionNumber = totalConnections.incrementAndGet();
                System.out.println("New connection #" + connectionNumber + " from "
                    + clientSocket.getInetAddress().getHostAddress() + ":" + clientSocket.getPort());

                try {
                    ClientHandler clientHandler = new ClientHandler(clientSocket, this);
                    Thread clientThread = new Thread(clientHandler, "Client-" + connectionNumber);
                    clientThread.start();
                } catch (IOException e) {
                    System.err.println("Could not set up connection #" + connectionNumber + ": " + e.getMessage());
                    try {
                        clientSocket.close();
                    } catch (IOException ignored) {
                        // Already failing; nothing more to do
                    }
                }
            }

        } catch (IOException e) {
            System.err.println("Failed to start server on port " + port + ": " + e.getMessage());
        } finally {
            stop();
        }
    }

    /**
     * Stop the chat server. Safe to call more than once and from any thread
     * (it runs from both the shutdown hook and the end of {@link #start()}).
     */
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        isRunning = false;

        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            System.err.println("Error closing server socket: " + e.getMessage());
        }

        String shutdownMsg = new Message(Message.MessageType.SYSTEM, "Server",
            "Server is shutting down. Goodbye!").toString();
        Collection<ClientHandler> clients = userManager.getActiveUsers().values();
        for (ClientHandler client : clients) {
            client.sendAndClose(shutdownMsg);
        }

        // Give writers a moment to flush the goodbye message before the JVM exits
        long deadline = System.currentTimeMillis() + SHUTDOWN_FLUSH_TIMEOUT_MS;
        for (ClientHandler client : clients) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            client.awaitWriter(remaining);
        }

        System.out.println("\n" + "=".repeat(50));
        System.out.println("Chat Server Stopped");
        System.out.println("Total connections served: " + totalConnections.get());
        System.out.println("=".repeat(50));
    }

    /**
     * Register a client under a username (thread-safe).
     *
     * @param username The client's username
     * @param handler The client's connection handler
     * @return UserManager.UserConnectionResult with connection details
     */
    public UserManager.UserConnectionResult addClient(String username, ClientHandler handler) {
        UserManager.UserConnectionResult result = userManager.addUser(username, handler);
        if (result.isSuccess()) {
            System.out.println("User '" + username + "' connected. Active users: " + userManager.getActiveUserCount());
        } else {
            System.out.println("Connection rejected for '" + username + "': " + result.getMessage());
        }
        return result;
    }

    /**
     * Unregister a client (thread-safe). Only removes the user if the given
     * handler is the one that registered it.
     *
     * @param username The username to remove
     * @param handler The handler that owns the username
     * @return true if the user was removed
     */
    public boolean removeClient(String username, ClientHandler handler) {
        boolean removed = userManager.removeUser(username, handler);
        if (removed) {
            System.out.println("User '" + username + "' disconnected. Active users: " + userManager.getActiveUserCount());
        }
        return removed;
    }

    /**
     * Check if a username is already taken (thread-safe)
     *
     * @param username The username to check
     * @return true if taken, false otherwise
     */
    public boolean isUsernameTaken(String username) {
        return userManager.isUserActive(username);
    }

    /**
     * Broadcast a message to all connected clients (thread-safe, non-blocking).
     * Broadcast messages skip the sender; system messages go to everyone.
     *
     * @param message The message to broadcast
     */
    public void broadcastMessage(Message message) {
        String formattedMessage = message.toString();
        boolean skipSender = message.getType() != Message.MessageType.SYSTEM;

        synchronized (broadcastLock) {
            for (Map.Entry<String, ClientHandler> entry : userManager.getActiveUsers().entrySet()) {
                if (skipSender && entry.getKey().equals(message.getSender())) {
                    continue;
                }
                // send() only enqueues. A client whose outbox is full is
                // disconnected by send(), and its reader thread unregisters it.
                entry.getValue().send(formattedMessage);
            }
        }

        if (message.getType() == Message.MessageType.BROADCAST) {
            System.out.println(message.getSender() + ": " + message.getContent());
        }
    }

    /**
     * @return Comma-separated list of connected usernames
     */
    public String getConnectedUsers() {
        return userManager.getConnectedUsersList();
    }

    /**
     * @return Number of active users
     */
    public int getActiveConnections() {
        return userManager.getActiveUserCount();
    }

    /**
     * @param username The username to look up
     * @return UserInfo if found, null otherwise
     */
    public UserManager.UserInfo getUserInfo(String username) {
        return userManager.getUserInfo(username);
    }

    /**
     * Print server statistics
     */
    public void printStats() {
        System.out.println(userManager.getServerStats());
        System.out.println("Total connections: " + totalConnections.get());
        System.out.println("Server port: " + port);
    }

    /**
     * Entry point.
     *
     * @param args Optional port number
     */
    public static void main(String[] args) {
        int port = 12345;

        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
                if (port < 1024 || port > 65535) {
                    System.err.println("Invalid port number. Using default port 12345");
                    port = 12345;
                }
            } catch (NumberFormatException e) {
                System.err.println("Invalid port format. Using default port 12345");
            }
        }

        ChatServer server = new ChatServer(port);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutdown signal received. Stopping server...");
            server.stop();
        }));

        server.start();
    }
}
