package warsha;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class Accounts {
    record Identity(String user, String role) {}
    record Session(String user, String role, String csrf, Instant expires) {}
    private record Credential(String role, String salt, String hash) {}
    private record Attempts(int count, Instant until) {}

    static final String FILE = "accounts.properties";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path file;
    private final Map<String, Credential> users = new TreeMap<>();
    private final Map<String, Attempts> attempts = new HashMap<>();
    private final Map<String, Session> sessions = new HashMap<>();
    private final byte[] dummySalt = random(16);

    Accounts(Path directory) throws IOException {
        file = directory.resolve(FILE);
        if (Files.exists(file)) {
            var props = new Properties();
            try (var in = Files.newInputStream(file)) {
                props.load(in);
            }
            for (String user : props.stringPropertyNames()) {
                String[] fields = props.getProperty(user).split(":");
                if (fields.length != 3 || !Set.of("OWNER", "DESK").contains(fields[0])) {
                    throw new IOException("Invalid account store");
                }
                users.put(user, new Credential(fields[0], fields[1], fields[2]));
            }
        }
    }

    synchronized boolean needsSetup() {
        return users.isEmpty();
    }

    synchronized List<Identity> list() {
        return users.entrySet().stream().map(e -> new Identity(e.getKey(), e.getValue().role())).toList();
    }

    synchronized String setup(String user, String password) {
        if (!needsSetup()) throw new IllegalStateException("An owner account already exists");
        Identity owner = add(user, password, "OWNER");
        attempts.clear();
        return startSession(owner.user(), owner.role(), Instant.now());
    }

    synchronized Identity add(String user, String password, String role) {
        user = normalize(user);
        if (!user.matches("[a-z0-9][a-z0-9._-]{2,31}")) {
            throw new IllegalArgumentException("Use 3 to 32 letters, digits, dots, underscores or hyphens for the username");
        }
        if (password.length() < 12 || password.length() > 128 || password.isBlank()) {
            throw new IllegalArgumentException("Use a password with 12 to 128 characters");
        }
        if (!Set.of("OWNER", "DESK").contains(role)) throw new IllegalArgumentException("Unknown role");
        if (users.containsKey(user)) throw new IllegalStateException("Username already in use");
        byte[] salt = random(16);
        users.put(user, new Credential(role, encode(salt), encode(hash(password, salt))));
        try {
            persist();
        } catch (IOException ex) {
            users.remove(user);
            throw new IllegalStateException("Account store unavailable", ex);
        }
        return new Identity(user, role);
    }

    synchronized String login(String user, String password) {
        user = normalize(user);
        Instant now = Instant.now();
        attempts.values().removeIf(a -> !now.isBefore(a.until()));
        if (!user.matches("[a-z0-9][a-z0-9._-]{2,31}")) user = "";
        Attempts perUser = attempts.get(user);
        Attempts global = attempts.get("*");
        if (limited(perUser, 5) || limited(global, 30)) throw new SecurityException("Sign-in unavailable. Try again later.");
        Credential saved = users.get(user);
        byte[] salt = saved == null ? dummySalt : Base64.getUrlDecoder().decode(saved.salt());
        byte[] expected = saved == null ? new byte[32] : Base64.getUrlDecoder().decode(saved.hash());
        byte[] actual = hash(password.length() > 128 ? "" : password, salt);
        boolean valid = MessageDigest.isEqual(expected, actual);
        Arrays.fill(actual, (byte) 0);
        if (saved == null || !valid) {
            attempts.put(user, increment(perUser, now));
            attempts.put("*", increment(global, now));
            throw new SecurityException("Sign-in failed. Check your credentials or try again later.");
        }
        attempts.remove(user);
        return startSession(user, saved.role(), now);
    }

    private String startSession(String user, String role, Instant now) {
        sessions.values().removeIf(s -> !now.isBefore(s.expires()));
        if (sessions.size() >= 1024) throw new IllegalStateException("Too many active sessions");
        String key = encode(random(32));
        sessions.put(key, new Session(user, role, encode(random(32)), now.plus(Duration.ofHours(8))));
        return key;
    }

    synchronized Session session(String key) {
        Session session = sessions.get(key);
        if (session == null || !Instant.now().isBefore(session.expires())) {
            sessions.remove(key);
            return null;
        }
        return session;
    }

    synchronized void logout(String key) {
        sessions.remove(key);
    }

    private void persist() throws IOException {
        var props = new Properties();
        users.forEach((user, c) -> props.setProperty(user, c.role() + ":" + c.salt() + ":" + c.hash()));
        Path tmp = Files.createTempFile(file.getParent(), "accounts-", ".tmp");
        try {
            try (var out = new java.io.FileOutputStream(tmp.toFile())) {
                props.store(out, "Warsha accounts");
                out.getFD().sync();
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Attempts increment(Attempts prior, Instant now) {
        return new Attempts(prior == null ? 1 : prior.count() + 1, now.plus(Duration.ofMinutes(10)));
    }

    private static boolean limited(Attempts attempts, int max) {
        return attempts != null && attempts.count() >= max;
    }

    private static String normalize(String user) {
        return user.strip().toLowerCase(Locale.ROOT);
    }

    private static byte[] random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] hash(String password, byte[] salt) {
        char[] characters = password.toCharArray();
        var spec = new PBEKeySpec(characters, salt, 600_000, 256);
        Arrays.fill(characters, '\0');
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Password hashing unavailable", ex);
        } finally {
            spec.clearPassword();
        }
    }
}
