# Multithreaded chat server

A Java TCP chat room with a command-line client. Each connection has a reader and a dedicated writer so a slow socket does not stall the entire room.

![Excerpt from the loopback test showing a conversation and reconnect](docs-demo.svg)

[Run the chat](#try-it-in-three-terminals) · [Inspect the 400-delivery check](smoke.py) · [Trace a broadcast](#how-a-line-reaches-the-room)

## Try it in three terminals

Use a JDK with javac and java on PATH. Tested with JDK 22 on Windows. From the repository root, run these commands in terminal 1.

~~~sh
javac server/*.java
javac client/*.java
java -cp server ChatServer 12345
~~~

In terminals 2 and 3, run the following command, then enter different names such as Alice and Bob.

~~~sh
java -cp client ChatClient localhost 12345
~~~

Send a line as Alice and watch Bob receive it. Stop Bob with Ctrl+C and reconnect under the same name. Alice sees a return notice with the connection count. Restarting the server clears that history.

## Verify the delivery guarantees

Run the integration test with Python 3.10+ and the JDK. It compiles both programs into temporary folders and starts a separate server on an ephemeral port. No Python packages are needed.

~~~sh
python smoke.py
~~~

The test uses TCP clients to exercise duplicate and invalid names, two-way chat, disconnect and reconnect. Then 20 senders each broadcast one unique line while a passive observer records the order. Each sender receives the other 19 messages. The observer receives all 20. The test checks all **400 deliveries** against the observed order. This measures correctness in a local run, not throughput.

## How a line reaches the room

~~~mermaid
flowchart TD
  A[Socket reader] --> B[Validate line]
  B --> C[Acquire broadcast lock]
  C --> D[Snapshot active users]
  D --> E[Enqueue for each recipient]
  E --> F[Per-client writer]
  F --> G[Recipient socket]
~~~

- **Ordering.** A single broadcast lock serializes enqueue operations. Chat messages skip the sender. System notices include everyone.
- **Backpressure.** Each writer drains a queue of up to 1,000 messages. A full queue disconnects that slow client instead of waiting for space.
- **Identity.** UserManager coordinates registration and removal. Names contain 1–32 ASCII letters, digits, underscores, dots or hyphens. Login times out after 60 seconds. Input lines are limited to 4,096 characters.
- **Tradeoffs.** Each broadcast visits the connected users. Two threads per client and in-memory name history make this a teaching project for small groups.

## Scope

Use a trusted test network. The listener accepts connections on available interfaces. Messages are plaintext and names are unauthenticated. Anyone can reuse a disconnected name. There is no persistent chat log or private messaging.

## License

This project is created for educational purposes. Feel free to use and modify for learning Java networking and multithreading concepts.
