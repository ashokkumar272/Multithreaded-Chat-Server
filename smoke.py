from pathlib import Path
import socket
import subprocess
import tempfile
import time
from contextlib import ExitStack

root = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as build, ExitStack() as stack:
    for folder in ("client", "server"):
        subprocess.run(["javac", "-d", str(Path(build)/folder),
                        *map(str, (root/folder).glob("*.java"))], check=True)
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        address = probe.getsockname()
    log = Path(build) / "server.log"
    output = stack.enter_context(log.open("w"))
    server = stack.enter_context(subprocess.Popen(
        ["java", "-cp", str(Path(build)/"server"), "ChatServer", str(address[1])],
        stdout=output, stderr=subprocess.STDOUT))
    stack.callback(server.terminate)

    def expect(reader, token):
        for _ in range(100):
            line = reader.readline()
            if not line:
                raise EOFError(token)
            if token in line:
                return line.strip()
        raise AssertionError(token)

    def login(name, reject=False):
        sock = stack.enter_context(socket.create_connection(address, timeout=4))
        reader = stack.enter_context(sock.makefile("r", encoding="utf8"))
        expect(reader, "username:")
        sock.sendall((name+"\n").encode())
        if reject:
            print(expect(reader, "ERROR:"))
        else:
            expect(reader, "You can now send")
        return sock, reader

    for _ in range(200):
        if server.poll() is not None:
            raise RuntimeError(log.read_text(errors="replace"))
        if "Listening on port" in log.read_text(errors="replace"):
            break
        time.sleep(.05)
    else:
        raise TimeoutError("Server startup")
    a, alice = login("Alice")
    b, bob = login("Bob")
    print(expect(alice, "Bob has joined"))
    login("Alice", True)
    login("invalid name", True)
    a.sendall(b"Can you see this?\n")
    print(expect(bob, "Can you see this?"))
    b.sendall(b"Yes, loud and clear.\n")
    print(expect(alice, "Yes, loud and clear."))
    bob.close()
    b.close()
    print(expect(alice, "Bob has left"))
    b, bob = login("Bob")
    print(expect(alice, "connection #2"))
    peers = [(a, alice), (b, bob)] + [login(f"User{i}") for i in range(18)]
    _, observer = login("Observer")
    for i, (sock, _) in enumerate(peers):
        sock.sendall(f"probe-{i:02d}!\n".encode())
    # A sender does not receive its own broadcast. Compare partial
    # orders using a passive observer as the reference.
    def probes(reader, count):
        return [expect(reader, "probe-").split("probe-")[-1] for _ in range(count)]

    order = probes(observer, len(peers))
    if sorted(order) != [f"{i:02d}!" for i in range(20)]:
        raise AssertionError(order)
    for i, (_, reader) in enumerate(peers):
        actual = probes(reader, len(peers)-1)
        if actual != [x for x in order if x != f"{i:02d}!"]:
            raise AssertionError(actual)
    print("PASS: 20 senders + 1 observer, 400 deliveries in consistent order")
