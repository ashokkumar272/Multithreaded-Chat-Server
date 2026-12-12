import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Terminal chat client.
 *
 * Usage: java ChatClient [host] [port]
 */
public class ChatClient {

    private static final String DEFAULT_HOST = "localhost";
    private static final int DEFAULT_PORT = 12345;

    /** Must match ClientHandler.ERROR_PREFIX on the server. */
    private static final String ERROR_PREFIX = "ERROR: ";

    private final String host;
    private final int port;
    private final Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8.name());
    private final AtomicBoolean disconnected = new AtomicBoolean(false);

    private Socket socket;
    private BufferedReader in;
    private PrintWriter out;
    private volatile boolean isConnected;
    private String username;

    public ChatClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public boolean connect() {
        try {
            System.out.println("Connecting to " + host + ":" + port);
            socket = new Socket(host, port);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            isConnected = true;
            System.out.println("Connected!\n");
            return true;
        } catch (UnknownHostException e) {
            System.err.println("Unknown host: " + host);
            return false;
        } catch (ConnectException e) {
            System.err.println("Connection refused. Check server is running.");
            return false;
        } catch (IOException e) {
            System.err.println("Connection error: " + e.getMessage());
            return false;
        }
    }

    public void start() {
        if (!connect()) return;

        try {
            String serverMessage;
            while ((serverMessage = in.readLine()) != null) {
                System.out.println(serverMessage);
                if (serverMessage.contains("Please enter your username:")) {
                    break;
                }
            }
            if (serverMessage == null) {
                System.err.println("Server closed the connection.");
                return;
            }

            System.out.print("Username: ");
            if (!scanner.hasNextLine()) {
                return;
            }
            username = scanner.nextLine().trim();

            if (username.isEmpty()) {
                System.out.println("Username cannot be empty!");
                return;
            }

            out.println(username);
            String response = in.readLine();
            if (response == null) {
                System.err.println("Server closed the connection.");
                return;
            }
            if (response.startsWith(ERROR_PREFIX)) {
                System.err.println(response.substring(ERROR_PREFIX.length()));
                return;
            }
            System.out.println(response);

            Thread listenerThread = new Thread(new ServerListener(), "server-listener");
            listenerThread.setDaemon(true);
            listenerThread.start();

            System.out.println("\nAll messages are broadcast to everyone. Start chatting!\n");
            handleUserInput();

        } catch (IOException e) {
            System.err.println("Chat error: " + e.getMessage());
        } finally {
            disconnect();
        }
    }

    private void handleUserInput() {
        while (isConnected && scanner.hasNextLine()) {
            String message = scanner.nextLine().trim();
            if (message.isEmpty()) continue;

            out.println(message);
            if (out.checkError()) {
                System.err.println("\nConnection lost!");
                isConnected = false;
            }
        }
    }

    /** Safe to call more than once (main thread, listener and shutdown hook all call it). */
    private void disconnect() {
        if (!disconnected.compareAndSet(false, true)) {
            return;
        }
        isConnected = false;
        System.out.println("\nDisconnecting...");
        try {
            if (socket != null) socket.close(); // also closes in/out
        } catch (IOException e) {
            System.err.println("Disconnect error: " + e.getMessage());
        }
        System.out.println("Disconnected!");
    }

    private class ServerListener implements Runnable {
        @Override
        public void run() {
            try {
                String serverMessage;
                while (isConnected && (serverMessage = in.readLine()) != null) {
                    if (serverMessage.startsWith(ERROR_PREFIX)) {
                        System.err.println(serverMessage.substring(ERROR_PREFIX.length()));
                    } else {
                        System.out.println(serverMessage);
                    }
                }
                if (isConnected) {
                    System.out.println("\nConnection closed by server.");
                }
            } catch (IOException e) {
                if (isConnected) {
                    System.err.println("\nConnection lost: " + e.getMessage());
                }
            }
            // The main thread is blocked reading stdin and won't notice the
            // server is gone, so exit here instead of leaving the client hung.
            if (isConnected) {
                disconnect();
                System.exit(0);
            }
        }
    }

    public static void main(String[] args) {
        String host = args.length > 0 ? args[0] : DEFAULT_HOST;
        int port = DEFAULT_PORT;
        if (args.length > 1) {
            try {
                port = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                System.err.println("Invalid port '" + args[1] + "'. Using " + DEFAULT_PORT);
            }
        }

        System.out.println("\nCHAT CLIENT\n");
        ChatClient client = new ChatClient(host, port);
        Runtime.getRuntime().addShutdownHook(new Thread(client::disconnect));
        client.start();
    }
}
