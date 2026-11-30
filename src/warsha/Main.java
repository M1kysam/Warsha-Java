package warsha;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

public final class Main {
    private static final int REQUEST_LIMIT = 1_500_000;
    private final Workshop workshop;
    private final Accounts accounts;
    private final Path data;
    private final Path media;
    private final int port;
    private final Object photoLock = new Object();

    private Main(Workshop workshop, Accounts accounts, Path data, int port) throws IOException {
        this.workshop = workshop;
        this.accounts = accounts;
        this.data = data;
        this.port = port;
        media = Files.createDirectories(data.resolve("media"));
    }

    public static void main(String[] args) throws Exception {
        boolean cli = args.length > 0 && args[0].equals("--cli");
        if (args.length > 0 && !cli && !args[0].equals("--web") || args.length > 3 || cli && args.length > 2) {
            System.out.println("Usage: java -jar warsha.jar [--web [data-folder [port]] | --cli [data-folder]]");
            return;
        }
        Path directory = Files.createDirectories(Path.of(args.length > 1 ? args[1] : "data").toAbsolutePath());
        int port = args.length > 2 ? Integer.parseInt(args[2]) : 8080;
        try (var workshop = new Workshop(directory)) {
            var app = new Main(workshop, new Accounts(directory), directory, port);
            if (cli) Terminal.run(app.workshop, app.accounts, app::backup);
            else {
                try {
                    app.serve();
                } catch (IOException ex) {
                    System.err.println("Could not start the local server on port " + port + ". "
                            + "Check that localhost is allowed and the port is available.");
                }
            }
        }
    }

    private void serve() throws IOException, InterruptedException {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        var workers = Executors.newFixedThreadPool(12);
        var alerts = Executors.newSingleThreadScheduledExecutor();
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
        alerts.scheduleWithFixedDelay(() -> {
            try { workshop.checkAlerts(); }
            catch (RuntimeException ex) { System.err.println("Alert scan failed: " + ex.getClass().getSimpleName()); }
        }, 0, 30, TimeUnit.SECONDS);
        var stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            alerts.shutdownNow();
            workers.shutdownNow();
            stop.countDown();
        }));
        System.out.println("Warsha is running at http://127.0.0.1:" + port);
        System.out.println("Data: " + data + " | Press Ctrl+C to stop.");
        stop.await();
    }

    private void handle(HttpExchange exchange) {
        try {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; "
                    + "img-src 'self' data: blob:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            validateHost(exchange);
            String path = exchange.getRequestURI().getRawPath();
            boolean post = exchange.getRequestMethod().equals("POST");
            if (!post && !exchange.getRequestMethod().equals("GET")) throw new RequestError(405, "Method unavailable");
            if (path.startsWith("/api/")) {
                if (post) validateOrigin(exchange);
                reply(exchange, 200, api(exchange, path, post));
            } else {
                if (post) throw new RequestError(405, "Method unavailable");
                asset(exchange, path);
            }
        } catch (RequestError ex) {
            error(exchange, ex.status, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            error(exchange, 400, ex.getMessage());
        } catch (IllegalStateException ex) {
            if (ex.getCause() == null) error(exchange, 409, ex.getMessage());
            else {
                System.err.println("Storage error: " + ex.getClass().getSimpleName());
                error(exchange, 500, "Could not save changes");
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("Request error: " + ex.getClass().getSimpleName());
            error(exchange, 500, "Request could not be completed");
        } finally {
            exchange.close();
        }
    }

    private Object api(HttpExchange exchange, String path, boolean post) throws IOException {
        if (path.equals("/api/setup")) {
            if (!post) return Map.of("required", accounts.needsSetup());
            var body = body(exchange);
            return signIn(exchange, body, true);
        }
        if (post && path.equals("/api/login")) return signIn(exchange, body(exchange), false);

        String[] parts = path.split("/", -1);
        if (parts.length == 4 && parts[2].equals("approval") && parts[3].matches("[A-Za-z0-9_-]{20,128}")) {
            var quote = post ? workshop.decide(parts[3], bool(body(exchange), "approved")) : workshop.findQuote(parts[3]);
            if (quote == null) throw new RequestError(404, "Approval link unavailable");
            return quote;
        }
        var session = staff(exchange);
        if (post && !session.csrf().equals(exchange.getRequestHeaders().getFirst("X-CSRF-Token"))) {
            throw new RequestError(403, "Refresh the page and try again");
        }
        String actor = session.user();
        boolean owner = session.role().equals("OWNER");
        if (!post) {
            switch (path) {
                case "/api/session": return sessionData(session);
                case "/api/config": return Map.of("states", Workshop.STATES, "reasons", Workshop.REASONS);
                case "/api/tickets": return workshop.tickets();
                case "/api/dashboard": requireOwner(owner); return workshop.dashboard();
                case "/api/audit": requireOwner(owner); return workshop.audit();
                case "/api/notices": requireOwner(owner); return workshop.notices();
                case "/api/users": requireOwner(owner); return accounts.list();
                default: break;
            }
        } else {
            switch (path) {
                case "/api/logout":
                    accounts.logout(cookie(exchange));
                    exchange.getResponseHeaders().add("Set-Cookie", "warsha=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
                    return Map.of("ok", true);
                case "/api/tickets":
                    return createTicket(actor, body(exchange));
                case "/api/backup":
                    requireOwner(owner);
                    return Map.of("file", backup().toString());
                case "/api/users":
                    requireOwner(owner);
                    var fields = body(exchange);
                    return accounts.add(string(fields, "user"), string(fields, "password"), string(fields, "role"));
                default: break;
            }
        }
        if (parts.length == 4 && post && parts[2].equals("notices")) {
            requireOwner(owner);
            workshop.resolveNotice(actor, parts[3], string(body(exchange), "result"));
            return Map.of("ok", true);
        }
        if (parts.length >= 4 && parts[2].equals("tickets")) {
            String id = parts[3];
            if (!post && parts.length == 4) {
                var ticket = workshop.ticket(id);
                if (ticket == null) throw new RequestError(404, "Ticket unavailable");
                return Map.of("ticket", ticket, "quotes", workshop.quotes(id));
            }
            if (post && parts.length == 5) {
                var fields = body(exchange);
                long version = number(fields, "version");
                return switch (parts[4]) {
                    case "move" -> {
                        boolean override = optionalBoolean(fields, "ownerOverride");
                        if (override) requireOwner(owner);
                        yield workshop.move(actor, id, version, string(fields, "state"), optionalString(fields, "reason"), override);
                    }
                    case "promise" -> workshop.promise(actor, id, version, time(fields, "promised"), string(fields, "reason"));
                    case "quote" -> workshop.quote(actor, id, version, string(fields, "description"), number(fields, "amount"));
                    case "pay" -> workshop.pay(actor, id, version, number(fields, "amount"), string(fields, "method"), optionalString(fields, "reference"));
                    default -> throw new RequestError(404, "Page unavailable");
                };
            }
        }
        throw new RequestError(404, "Page unavailable");
    }

    private Object signIn(HttpExchange exchange, Map<?, ?> fields, boolean setup) {
        String user = string(fields, "user");
        String password = string(fields, "password");
        try {
            String key = setup ? accounts.setup(user, password) : accounts.login(user, password);
            exchange.getResponseHeaders().add("Set-Cookie", "warsha=" + key + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=28800");
            return sessionData(accounts.session(key));
        } catch (SecurityException ex) {
            throw new RequestError(401, ex.getMessage());
        }
    }

    private static Map<String, String> sessionData(Accounts.Session session) {
        return Map.of("user", session.user(), "role", session.role(), "csrf", session.csrf());
    }

    private Accounts.Session staff(HttpExchange exchange) {
        var session = accounts.session(cookie(exchange));
        if (session == null) throw new RequestError(401, "Sign in to continue");
        return session;
    }

    private static String cookie(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Cookie");
        if (header != null) {
            for (String cookie : header.split(";")) {
                if (cookie.strip().startsWith("warsha=")) return cookie.strip().substring(7);
            }
        }
        return "";
    }

    private static void requireOwner(boolean owner) {
        if (!owner) throw new RequestError(403, "Owner access required");
    }

    private void validateHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (!("127.0.0.1:" + port).equals(host) && !("localhost:" + port).equals(host)) {
            throw new RequestError(403, "Open Warsha using its local address");
        }
    }

    private static void validateOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origin.equals("http://" + exchange.getRequestHeaders().getFirst("Host"))) {
            throw new RequestError(403, "Request origin denied");
        }
    }

    private Workshop.Ticket createTicket(String actor, Map<?, ?> fields) throws IOException {
        synchronized (photoLock) {
            String photo = storePhoto(optionalString(fields, "photo"));
            try {
                return workshop.create(actor, string(fields, "plate"), string(fields, "phone"),
                        string(fields, "customer"), string(fields, "service"), photo, time(fields, "promised"),
                        number(fields, "base"), optionalBoolean(fields, "smsOnly"));
            } catch (RuntimeException ex) {
                if (!photo.isEmpty()) Files.deleteIfExists(media.resolve(photo.substring(7)));
                throw ex;
            }
        }
    }

    private String storePhoto(String image) throws IOException {
        if (image.isEmpty()) return "";
        int separator = image.indexOf(',');
        if (separator < 0) throw new IllegalArgumentException("Upload a JPEG, PNG or WebP image");
        String ext = switch (image.substring(0, separator)) {
            case "data:image/jpeg;base64" -> "jpg";
            case "data:image/png;base64" -> "png";
            case "data:image/webp;base64" -> "webp";
            default -> throw new IllegalArgumentException("Upload a JPEG, PNG or WebP image");
        };
        byte[] bytes = Base64.getDecoder().decode(image.substring(separator + 1));
        if (bytes.length > 1_048_576 || !matchesImage(bytes, ext)) throw new IllegalArgumentException("Upload a valid image up to 1 MiB");
        String name = UUID.randomUUID() + "." + ext;
        Files.write(media.resolve(name), bytes, StandardOpenOption.CREATE_NEW);
        return "/media/" + name;
    }

    private static boolean matchesImage(byte[] bytes, String ext) {
        if (bytes.length < 12) return false;
        return switch (ext) {
            case "jpg" -> bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff;
            case "png" -> Arrays.equals(Arrays.copyOf(bytes, 8), new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
            case "webp" -> new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                    && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP");
            default -> false;
        };
    }

    private void asset(HttpExchange exchange, String path) throws IOException {
        if (path.matches("/media/[a-f0-9-]{36}\\.(jpg|png|webp)")) {
            staff(exchange);
            Path file = media.resolve(path.substring(7));
            if (!Files.isRegularFile(file)) throw new RequestError(404, "Photo unavailable");
            String type = path.endsWith(".jpg") ? "jpeg" : path.substring(path.lastIndexOf('.') + 1);
            send(exchange, 200, "image/" + type, Files.readAllBytes(file));
            return;
        }
        String name = path.equals("/") ? "index.html" : path.substring(1);
        String mime = switch (name) {
            case "index.html" -> "text/html";
            case "app.js" -> "text/javascript";
            case "style.css" -> "text/css";
            default -> throw new RequestError(404, "Page unavailable");
        };
        try (var in = Main.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new RequestError(404, "Page unavailable");
            send(exchange, 200, mime + "; charset=utf-8", in.readAllBytes());
        }
    }

    private Path backup() {
        synchronized (photoLock) {
            Path temp = null;
            Path snapshot = null;
            try {
                snapshot = workshop.backup();
                Path backups = Files.createDirectories(data.resolve("backups"));
                temp = Files.createTempFile(backups, "archive-", ".tmp");
                Path archive = backups.resolve("warsha-" + Instant.now().toEpochMilli() + "-" + UUID.randomUUID() + ".zip");
                try (var out = new ZipOutputStream(Files.newOutputStream(temp));
                     var files = Files.list(media)) {
                    addFile(out, snapshot, "workshop.dat");
                    synchronized (accounts) {
                        addFile(out, data.resolve(Accounts.FILE), Accounts.FILE);
                    }
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        addFile(out, file, "media/" + file.getFileName());
                    }
                }
                Files.move(temp, archive, StandardCopyOption.ATOMIC_MOVE);
                return archive;
            } catch (IOException ex) {
                throw new IllegalStateException("Backup failed", ex);
            } finally {
                deleteTemporary(temp);
                deleteTemporary(snapshot);
            }
        }
    }

    private static void deleteTemporary(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException ex) { System.err.println("Could not remove temporary backup file"); }
    }

    private static void addFile(ZipOutputStream out, Path file, String name) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        Files.copy(file, out);
        out.closeEntry();
    }

    private static Map<?, ?> body(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
            throw new RequestError(415, "Send a JSON request");
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(REQUEST_LIMIT + 1);
        if (bytes.length > REQUEST_LIMIT) throw new RequestError(413, "Request too large");
        return Json.object(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String string(Map<?, ?> body, String key) {
        if (body.get(key) instanceof String s) return s;
        throw new IllegalArgumentException("Missing or invalid " + key);
    }

    private static String optionalString(Map<?, ?> body, String key) {
        return body.containsKey(key) ? string(body, key) : "";
    }

    private static long number(Map<?, ?> body, String key) {
        if (body.get(key) instanceof Long n) return n;
        throw new IllegalArgumentException("Missing or invalid " + key);
    }

    private static boolean bool(Map<?, ?> body, String key) {
        if (body.get(key) instanceof Boolean b) return b;
        throw new IllegalArgumentException("Missing or invalid " + key);
    }

    private static boolean optionalBoolean(Map<?, ?> body, String key) {
        return body.containsKey(key) && bool(body, key);
    }

    private static Instant time(Map<?, ?> body, String key) {
        try { return Instant.parse(string(body, key)); }
        catch (DateTimeParseException ex) { throw new IllegalArgumentException("Enter a valid date and time"); }
    }

    private static void reply(HttpExchange exchange, int status, Object value) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", Json.encode(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void error(HttpExchange exchange, int status, String message) {
        try { reply(exchange, status, Map.of("error", message == null ? "Invalid request" : message)); }
        catch (IOException ignored) { /* Client disconnected. */ }
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] data) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, data.length);
        try (var response = exchange.getResponseBody()) { response.write(data); }
    }

    private static final class RequestError extends RuntimeException {
        private final int status;
        private RequestError(int status, String message) { super(message); this.status = status; }
    }
}
