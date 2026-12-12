import java.io.*;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * ClientHandler manages one client connection.
 *
 * Each client uses two threads:
 * - a reader thread (this Runnable) that parses input and hands messages to the server
 * - a writer thread that drains a bounded outbox and writes to the socket
 *
 * Other threads never write to this client's socket directly. They call
 * {@link #send(String)}, which only enqueues and never blocks. If a client
 * stops reading and its outbox fills up, it is disconnected, so one slow
 * client cannot stall the rest of the chat.
 *
 * @author Ashok Kumar
 * @version 1.1
 */
public class ClientHandler implements Runnable {

    /** Prefix for protocol errors; clients treat lines starting with this as a rejection. */
    public static final String ERROR_PREFIX = "ERROR: ";

    private static final int MAX_QUEUED_MESSAGES = 1000;
    private static final int MAX_LINE_LENGTH = 4096;
    private static final int LOGIN_TIMEOUT_MS = 60_000;
    private static final long WRITER_DRAIN_TIMEOUT_MS = 2_000;
    private static final Pattern VALID_USERNAME = Pattern.compile("[A-Za-z0-9_.-]{1,32}");

    /** Sentinel that tells the writer thread to flush and close. Compared by identity. */
    private static final String END_OF_STREAM = new String("<end-of-stream>");

    private final Socket clientSocket;
    private final ChatServer server;
    private final Reader in;
    private final PrintWriter out;
    private final BlockingQueue<String> outbox = new LinkedBlockingQueue<>(MAX_QUEUED_MESSAGES);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile String username;
    private volatile boolean registered;
    private Thread writerThread;

    /** Thrown when a client sends a line longer than {@link #MAX_LINE_LENGTH}. */
    private static class LineTooLongException extends IOException {
        LineTooLongException() { super("Line exceeds " + MAX_LINE_LENGTH + " characters"); }
    }

    /**
     * @param socket The client socket connection
     * @param server Reference to the main ChatServer
     * @throws IOException if the socket streams cannot be opened
     */
    public ClientHandler(Socket socket, ChatServer server) throws IOException {
        this.clientSocket = socket;
        this.server = server;
        this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.out = new PrintWriter(new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)), false);
    }

    @Override
    public void run() {
        writerThread = new Thread(this::writeLoop, Thread.currentThread().getName() + "-writer");
        writerThread.setDaemon(true);
        writerThread.start();

        try {
            send("Welcome to the Chat Server!");
            send("Please enter your username:");

            clientSocket.setSoTimeout(LOGIN_TIMEOUT_MS);
            String requestedName = readBoundedLine();
            clientSocket.setSoTimeout(0);

            String validationError = validateUsername(requestedName);
            if (validationError != null) {
                send(ERROR_PREFIX + validationError);
                return;
            }
            requestedName = requestedName.trim();

            UserManager.UserConnectionResult result = server.addClient(requestedName, this);
            if (!result.isSuccess()) {
                send(ERROR_PREFIX + result.getMessage());
                return;
            }

            // Set only after registering, so cleanup never removes a user this handler doesn't own
            username = requestedName;
            registered = true;

            send(result.getMessage());

            String joinMessage = result.getUserInfo().getTotalConnections() == 1
                ? username + " has joined the chat for the first time!"
                : username + " has returned to the chat (connection #" + result.getUserInfo().getTotalConnections() + ")";
            server.broadcastMessage(new Message(Message.MessageType.SYSTEM, "Server", joinMessage));

            send("You can now send messages. All messages are broadcast to everyone.");

            String inputLine;
            while (!closed.get() && (inputLine = readBoundedLine()) != null) {
                processMessage(inputLine.trim());
            }

        } catch (LineTooLongException e) {
            send(ERROR_PREFIX + "Message too long (max " + MAX_LINE_LENGTH + " characters). Disconnecting.");
        } catch (SocketTimeoutException e) {
            send(ERROR_PREFIX + "Login timed out. Disconnecting.");
        } catch (SocketException e) {
            if (!closed.get()) {
                System.out.println("Client " + describe() + " disconnected");
            }
        } catch (IOException e) {
            System.err.println("Error handling client " + describe() + ": " + e.getMessage());
        } finally {
            cleanup();
        }
    }

    /**
     * Queue a line for delivery to this client. Never blocks.
     *
     * @param line The line to send
     * @return true if queued; false if the client is closed or was dropped as too slow
     */
    public boolean send(String line) {
        if (closed.get()) {
            return false;
        }
        if (!outbox.offer(line)) {
            System.err.println("Dropping slow client " + describe() + ": outbox full");
            close(false);
            return false;
        }
        return true;
    }

    /**
     * Send a final message and close the connection after it is flushed.
     * Used by the server during shutdown.
     */
    public void sendAndClose(String line) {
        send(line);
        close(true);
    }

    /**
     * Wait up to the given time for the writer thread to finish flushing.
     */
    public void awaitWriter(long millis) {
        Thread t = writerThread;
        if (t != null) {
            try {
                t.join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void writeLoop() {
        try {
            while (true) {
                String line = outbox.take();
                if (line == END_OF_STREAM) {
                    break;
                }
                out.print(line);
                out.print("\n");
                // Batch writes: flush only when there's nothing else waiting
                if (outbox.isEmpty()) {
                    out.flush();
                }
                if (out.checkError()) {
                    break;
                }
            }
            out.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeSocket();
        }
    }

    private void processMessage(String message) {
        if (message.isEmpty()) {
            return;
        }
        server.broadcastMessage(new Message(Message.MessageType.BROADCAST, username, message));
    }

    /**
     * Read one line, rejecting lines longer than {@link #MAX_LINE_LENGTH}.
     * BufferedReader.readLine() has no limit, so one client could exhaust server memory.
     *
     * @return The line without its terminator, or null at end of stream
     */
    private String readBoundedLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                return stripCarriageReturn(sb);
            }
            if (sb.length() >= MAX_LINE_LENGTH) {
                throw new LineTooLongException();
            }
            sb.append((char) c);
        }
        return sb.length() > 0 ? stripCarriageReturn(sb) : null;
    }

    private static String stripCarriageReturn(StringBuilder sb) {
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\r') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    private static String validateUsername(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "Username cannot be empty. Disconnecting.";
        }
        String trimmed = name.trim();
        if (!VALID_USERNAME.matcher(trimmed).matches()) {
            return "Invalid username. Use 1-32 letters, digits, '_', '.' or '-'. Disconnecting.";
        }
        if (trimmed.equalsIgnoreCase("Server")) {
            return "Username 'Server' is reserved. Disconnecting.";
        }
        return null;
    }

    /**
     * Close the connection.
     *
     * @param graceful if true, let the writer flush queued messages first;
     *                 if false, drop the queue and close the socket now
     */
    private void close(boolean graceful) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (graceful && outbox.offer(END_OF_STREAM)) {
            return; // writer flushes, then closes the socket
        }
        outbox.clear();
        outbox.offer(END_OF_STREAM);
        closeSocket();
    }

    private void closeSocket() {
        try {
            clientSocket.close();
        } catch (IOException e) {
            // Nothing useful to do; the socket is unusable either way
        }
    }

    /**
     * Runs once, when the reader thread exits. Unregisters the user only if this
     * handler registered it, so a rejected duplicate login can't remove the real user.
     */
    private void cleanup() {
        if (registered && server.removeClient(username, this)) {
            server.broadcastMessage(new Message(Message.MessageType.SYSTEM, "Server",
                username + " has left the chat"));
        }
        close(true);
        awaitWriter(WRITER_DRAIN_TIMEOUT_MS);
        closeSocket(); // in case the writer is stuck on a peer that stopped reading
    }

    private String describe() {
        String name = username;
        return name != null ? name : clientSocket.getRemoteSocketAddress().toString();
    }

    public String getUsername() {
        return username;
    }

    public boolean isConnected() {
        return !closed.get();
    }
}
