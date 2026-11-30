package warsha;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** The workshop's source of truth. A mutation publishes only after its snapshot is durable. */
public final class Workshop implements AutoCloseable {
    public static final List<String> STATES = List.of("QUEUED", "IN_PROGRESS", "BLOCKED", "READY", "CLOSED");
    public static final List<String> REASONS = List.of("PARTS", "APPROVAL", "CAPACITY", "DIAGNOSIS", "CUSTOMER", "OTHER");

    private static final List<String> PAYMENT_METHODS = List.of("CASH", "INSTAPAY", "WALLET", "CARD", "TRANSFER");
    private static final List<String> DELIVERY_RESULTS = List.of("SIMULATED", "FAILED", "SENT", "RETRY");
    private static final ZoneId SHOP_ZONE = ZoneId.of("Africa/Cairo");
    private static final Duration QUOTE_LIFETIME = Duration.ofHours(48);
    private static final long MAX_AMOUNT = 100_000_000_000L;
    private static final int STORE_VERSION = 1;
    private static final int STORE_MAGIC = 0x57525348; // WRSH
    private static final int MAX_ROWS = 2_000_000;
    private final SecureRandom random = new SecureRandom();

    public record Ticket(String id, String plate, String phone, String customer, String service,
                         String photo, String state, String reason, Instant promised, long base,
                         long total, long paid, long version, boolean smsOnly) {
        private Ticket change(String state, String reason, Instant promised, long total, long paid) {
            return new Ticket(id, plate, phone, customer, service, photo, state, reason,
                    promised, base, total, paid, version + 1, smsOnly);
        }
    }
    public record Quote(String id, String ticketId, String description, long amount, String state, String token) {
        private Quote withState(String nextState) {
            return new Quote(id, ticketId, description, amount, nextState, token);
        }
    }
    public record Notice(String id, String ticketId, String channel, String message, String state) {
        private Notice withState(String nextState) {
            return new Notice(id, ticketId, channel, message, nextState);
        }
    }
    public record Audit(Instant time, String actor, String action, String target, String detail) {}
    public record Dashboard(long active, long overdue, long ready, long collectedToday, long outstanding) {}

    private record QuoteEntry(Quote quote, Instant expires) {
        Quote current(Instant now) {
            if (quote.state().equals("PENDING") && !now.isBefore(expires)) {
                return quote.withState("EXPIRED");
            }
            return quote;
        }
    }
    private record Payment(Instant time, String ticketId, long amount, String method, String reference) {}

    private static final class Store {
        final Map<String, Ticket> tickets;
        final Map<String, QuoteEntry> quotes;
        final Map<String, Notice> notices;
        final List<Audit> audit;
        final List<Payment> payments;
        final Set<String> alerted;

        Store() {
            tickets = new LinkedHashMap<>();
            quotes = new LinkedHashMap<>();
            notices = new LinkedHashMap<>();
            audit = new ArrayList<>();
            payments = new ArrayList<>();
            alerted = new LinkedHashSet<>();
        }

        Store(Store before) {
            tickets = new LinkedHashMap<>(before.tickets);
            quotes = new LinkedHashMap<>(before.quotes);
            notices = new LinkedHashMap<>(before.notices);
            audit = new ArrayList<>(before.audit);
            payments = new ArrayList<>(before.payments);
            alerted = new LinkedHashSet<>(before.alerted);
        }
    }

    private final Path directory;
    private final Path storeFile;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private Store store;

    public Workshop(Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        Files.createDirectories(this.directory);
        storeFile = this.directory.resolve("workshop.dat");
        lockChannel = FileChannel.open(this.directory.resolve("workshop.lock"), CREATE, WRITE);
        FileLock obtained = null;
        try {
            try {
                obtained = lockChannel.tryLock();
            } catch (OverlappingFileLockException conflict) {
                throw new IOException("Workshop data is already in use.", conflict);
            }
            if (obtained == null) {
                throw new IOException("Workshop data is already in use.");
            }
            store = Files.notExists(storeFile) ? new Store() : read(storeFile);
        } catch (IOException | RuntimeException failure) {
            try {
                lockChannel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        lock = obtained;
    }

    public synchronized List<Ticket> tickets() {
        return new ArrayList<>(store.tickets.values()).reversed();
    }

    public synchronized Ticket ticket(String id) {
        return requireTicket(store, id);
    }

    public synchronized Ticket create(String actor, String plate, String phone, String customer,
                                      String service, String photo, Instant promised, long base,
                                      boolean smsOnly) {
        String cleanPlate = required(plate, "Plate", 24).toUpperCase(Locale.ROOT);
        if (!cleanPlate.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} -]{0,23}")) {
            throw new IllegalArgumentException("Use letters, digits, spaces, or hyphens for the plate.");
        }
        String cleanPhone = required(phone, "Phone", 32).replaceAll("[ ()-]", "");
        if (!cleanPhone.matches("\\+?[0-9]{8,15}")) {
            throw new IllegalArgumentException("Enter a phone number with 8 to 15 digits.");
        }
        String cleanCustomer = required(customer, "Customer", 100);
        String cleanService = required(service, "Service", 500);
        String cleanPhoto = optional(photo, "Photo reference", 2048);
        validatePromise(promised);
        validateAmount(base, true);
        return transact(next -> {
            String id = id("W", next.tickets.size());
            Ticket created = new Ticket(id, cleanPlate, cleanPhone, cleanCustomer, cleanService,
                    cleanPhoto, "QUEUED", "", promised, base, base, 0, 1, smsOnly);
            next.tickets.put(id, created);
            audit(next, actor, "TICKET_CREATED", id, "Created in QUEUED.");
            queue(next, created, "Ticket " + id + " is booked. " + promiseText(promised));
            return created;
        });
    }

    public synchronized Ticket move(String actor, String id, long version, String state,
                                    String reason, boolean ownerOverride) {
        Ticket before = atVersion(store, id, version);
        String target = option(state, "Status", STATES);
        String code = reasonCode(reason, ownerOverride || target.equals("BLOCKED"));
        if (target.equals(before.state())) {
            throw new IllegalArgumentException("Choose a different status.");
        }
        if (!ownerOverride && !allows(before.state(), target)) {
            throw new IllegalStateException("That status change requires an owner override.");
        }
        boolean release = target.equals("READY") || target.equals("CLOSED");
        if (release && hasPendingQuote(store, id, Instant.now())) {
            throw new IllegalStateException("Resolve the pending approval before releasing this ticket.");
        }
        return transact(next -> {
            Ticket after = before.change(target, code, before.promised(), before.total(), before.paid());
            next.tickets.put(id, after);
            audit(next, actor, ownerOverride ? "STATUS_OVERRIDE" : "STATUS_CHANGED", id,
                    before.state() + " to " + target + (code.isEmpty() ? "" : " (" + code + ")"));
            queue(next, after, "Ticket " + id + " status: " + displayState(target) + ".");
            return after;
        });
    }

    public synchronized Ticket promise(String actor, String id, long version, Instant promised, String reason) {
        Ticket before = atVersion(store, id, version);
        if (!isOpen(before)) {
            throw new IllegalStateException("Only active work can be rescheduled.");
        }
        validatePromise(promised);
        if (before.promised().equals(promised)) {
            throw new IllegalArgumentException("Choose a different ready time.");
        }
        String explanation = required(reason, "Rescheduling reason", 250);
        return transact(next -> {
            Ticket after = before.change(before.state(), before.reason(), promised, before.total(), before.paid());
            next.tickets.put(id, after);
            audit(next, actor, "PROMISE_CHANGED", id,
                    before.promised() + " to " + promised + ". " + explanation);
            queue(next, after, "Ticket " + id + " has a new ready time. " + promiseText(promised));
            return after;
        });
    }

    public synchronized Quote quote(String actor, String id, long version, String description, long amount) {
        Ticket before = atVersion(store, id, version);
        if (!isOpen(before)) {
            throw new IllegalStateException("Only active work can receive an extra work quote.");
        }
        String work = required(description, "Extra work description", 500);
        validateAmount(amount, false);
        Instant now = Instant.now();
        if (hasPendingQuote(store, id, now)) {
            throw new IllegalStateException("This ticket already has a pending approval.");
        }
        if (before.total() + amount > MAX_AMOUNT) {
            throw new IllegalArgumentException("This quote exceeds the maximum ticket total.");
        }
        return transact(next -> {
            String quoteId = id("Q", next.quotes.size());
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Quote quote = new Quote(quoteId, id, work, amount, "PENDING", token);
            next.quotes.put(token, new QuoteEntry(quote, now.plus(QUOTE_LIFETIME)));
            next.tickets.put(id, before.change(before.state(), before.reason(),
                    before.promised(), before.total(), before.paid()));
            audit(next, actor, "QUOTE_CREATED", id, quoteId + " for " + amount + " piastres.");
            queue(next, before, "Extra work approval requested for ticket " + id
                    + " (" + quoteId + "). Open /?approval=" + token);
            return quote;
        });
    }

    public synchronized Quote findQuote(String token) {
        return activeLink(store, token).quote();
    }

    public synchronized Quote decide(String token, boolean approved) {
        QuoteEntry entry = activeLink(store, token);
        Quote quote = entry.quote();
        String result = approved ? "APPROVED" : "DECLINED";
        if (quote.state().equals(result)) {
            return quote;
        }
        if (!quote.state().equals("PENDING")) {
            throw new IllegalStateException("This approval is no longer open.");
        }
        return transact(next -> {
            Ticket before = requireTicket(next, quote.ticketId());
            long total = approved ? before.total() + quote.amount() : before.total();
            Ticket after = before.change(before.state(), before.reason(), before.promised(), total, before.paid());
            Quote decision = quote.withState(result);
            next.quotes.put(token, new QuoteEntry(decision, entry.expires()));
            next.tickets.put(before.id(), after);
            audit(next, "customer-link", "QUOTE_" + result, before.id(), quote.id());
            queue(next, after, "Extra work quote " + quote.id() + " was " + result.toLowerCase(Locale.ROOT) + ".");
            return decision;
        });
    }

    public synchronized Ticket pay(String actor, String id, long version, long amount,
                                   String method, String reference) {
        Ticket before = atVersion(store, id, version);
        validateAmount(amount, false);
        if (amount > before.total() - before.paid()) {
            throw new IllegalArgumentException("Payment exceeds the outstanding balance.");
        }
        String mode = option(method, "Payment method", PAYMENT_METHODS);
        String ref = mode.equals("CASH") ? optional(reference, "Payment reference", 100)
                : required(reference, "Payment reference", 100);
        if (!ref.isEmpty() && store.payments.stream().anyMatch(payment ->
                payment.method().equals(mode) && payment.reference().equalsIgnoreCase(ref))) {
            throw new IllegalStateException("That payment reference is already recorded.");
        }
        return transact(next -> {
            Ticket after = before.change(before.state(), before.reason(), before.promised(),
                    before.total(), before.paid() + amount);
            next.payments.add(new Payment(Instant.now(), id, amount, mode, ref));
            next.tickets.put(id, after);
            audit(next, actor, "PAYMENT_RECORDED", id, amount + " piastres via " + mode + ".");
            queue(next, after, "Payment recorded for ticket " + id + ".");
            return after;
        });
    }

    public synchronized List<Quote> quotes(String id) {
        requireTicket(store, id);
        Instant now = Instant.now();
        return store.quotes.values().stream().map(entry -> entry.current(now))
                .filter(quote -> quote.ticketId().equals(id)).toList().reversed();
    }

    public synchronized List<Notice> notices() {
        return new ArrayList<>(store.notices.values()).reversed();
    }

    public synchronized void resolveNotice(String actor, String id, String result) {
        Notice notice = store.notices.get(id);
        if (notice == null) {
            throw new IllegalArgumentException("Notification was not found.");
        }
        String outcome = option(result, "Delivery result", DELIVERY_RESULTS);
        String state = outcome.equals("RETRY") ? "PENDING" : outcome;
        if (notice.state().equals(state)) {
            return;
        }
        boolean retry = outcome.equals("RETRY");
        if (retry ? !notice.state().equals("FAILED") : !notice.state().equals("PENDING")) {
            throw new IllegalStateException("This notification is already resolved.");
        }
        if (retry && notice.channel().equals("WHATSAPP")) {
            throw new IllegalStateException("Use the queued SMS fallback after a WhatsApp failure.");
        }
        transact(next -> {
            next.notices.put(id, notice.withState(state));
            audit(next, actor, "NOTICE_" + outcome, notice.ticketId(), id + " via " + notice.channel());
            if (state.equals("FAILED") && notice.channel().equals("WHATSAPP")) {
                enqueue(next, notice.ticketId(), "SMS", notice.message());
            }
            return null;
        });
    }

    public synchronized List<Audit> audit() {
        return new ArrayList<>(store.audit).reversed();
    }

    public synchronized Dashboard dashboard() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.ofInstant(now, SHOP_ZONE);
        long active = 0;
        long overdue = 0;
        long ready = 0;
        long outstanding = 0;
        for (Ticket ticket : store.tickets.values()) {
            if (isOpen(ticket)) {
                active++;
                if (!now.isBefore(ticket.promised())) {
                    overdue++;
                }
            }
            if (ticket.state().equals("READY")) {
                ready++;
            }
            outstanding += ticket.total() - ticket.paid();
        }
        long collected = store.payments.stream()
                .filter(payment -> LocalDate.ofInstant(payment.time(), SHOP_ZONE).equals(today))
                .mapToLong(Payment::amount).sum();
        return new Dashboard(active, overdue, ready, collected, outstanding);
    }

    public synchronized Path backup() {
        requireOpen();
        try {
            Path backups = Files.createDirectories(directory.resolve("backups"));
            Path target = backups.resolve("workshop-" + UUID.randomUUID() + ".dat");
            write(target, store);
            return target;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to create workshop backup.", failure);
        }
    }

    public synchronized void checkAlerts() {
        Instant now = Instant.now();
        List<Ticket> overdue = store.tickets.values().stream()
                .filter(Workshop::isOpen)
                .filter(ticket -> !now.isBefore(ticket.promised()))
                .filter(ticket -> !store.alerted.contains(alertKey(ticket)))
                .toList();
        if (overdue.isEmpty()) {
            return;
        }
        transact(next -> {
            for (Ticket ticket : overdue) {
                next.alerted.add(alertKey(ticket));
                audit(next, "scheduler", "PROMISE_OVERDUE", ticket.id(), promiseText(ticket.promised()));
                queue(next, ticket, "Ticket " + ticket.id()
                        + " has passed its ready time. Please contact the workshop for an update.");
            }
            return null;
        });
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } finally {
            lockChannel.close();
        }
    }

    private <T> T transact(Function<Store, T> operation) {
        requireOpen();
        Store next = new Store(store);
        T result = operation.apply(next);
        try {
            write(storeFile, next);
        } catch (IOException failure) {
            throw new IllegalStateException("Workshop data could not be saved. No change was applied.", failure);
        }
        store = next;
        return result;
    }

    private void requireOpen() {
        if (!lock.isValid()) {
            throw new IllegalStateException("Workshop is closed.");
        }
    }

    private static String id(String prefix, int count) {
        return prefix + "-" + String.format(Locale.ROOT, "%04d", count + 1);
    }

    private static Ticket requireTicket(Store source, String id) {
        Ticket ticket = source.tickets.get(id);
        if (ticket == null) {
            throw new IllegalArgumentException("Ticket was not found.");
        }
        return ticket;
    }

    private static Ticket atVersion(Store source, String id, long version) {
        Ticket ticket = requireTicket(source, id);
        if (ticket.version() != version) {
            throw new IllegalStateException("This ticket changed. Refresh and try again.");
        }
        return ticket;
    }

    private static QuoteEntry activeLink(Store source, String token) {
        QuoteEntry entry = source.quotes.get(token);
        if (entry == null || !Instant.now().isBefore(entry.expires())) {
            throw new IllegalArgumentException("This approval link is invalid or expired.");
        }
        return entry;
    }

    private static boolean hasPendingQuote(Store source, String id, Instant now) {
        return source.quotes.values().stream().anyMatch(entry -> entry.quote().ticketId().equals(id)
                && entry.current(now).state().equals("PENDING"));
    }

    private static boolean allows(String from, String to) {
        return switch (from) {
            case "QUEUED", "BLOCKED" -> to.equals("IN_PROGRESS");
            case "IN_PROGRESS" -> to.equals("BLOCKED") || to.equals("READY");
            case "READY" -> to.equals("CLOSED");
            default -> false;
        };
    }

    private static boolean isOpen(Ticket ticket) {
        return switch (ticket.state()) {
            case "QUEUED", "IN_PROGRESS", "BLOCKED" -> true;
            default -> false;
        };
    }

    private static String displayState(String state) {
        return state.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private static void validatePromise(Instant promised) {
        Instant now = Instant.now();
        if (promised == null || !promised.isAfter(now) || promised.isAfter(now.plus(Duration.ofDays(365)))) {
            throw new IllegalArgumentException("Choose a ready time within the next 365 days.");
        }
    }

    private static void validateAmount(long amount, boolean zeroAllowed) {
        if (amount < (zeroAllowed ? 0 : 1) || amount > MAX_AMOUNT) {
            throw new IllegalArgumentException("Enter an amount within the supported range.");
        }
    }

    private static String required(String value, String label, int limit) {
        String clean = optional(value, label, limit);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return clean;
    }

    private static String optional(String value, String label, int limit) {
        String clean = value == null ? "" : value.strip();
        if (clean.length() > limit || clean.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(label + " contains unsupported characters or is too long.");
        }
        return clean;
    }

    private static String option(String value, String label, List<String> allowed) {
        String choice = required(value, label, 40).toUpperCase(Locale.ROOT);
        if (!allowed.contains(choice)) {
            throw new IllegalArgumentException("Choose a supported " + label.toLowerCase(Locale.ROOT) + ".");
        }
        return choice;
    }

    private static String reasonCode(String value, boolean required) {
        String clean = optional(value, "Reason", 40);
        if (clean.isEmpty() && !required) {
            return clean;
        }
        return option(clean, "Reason", REASONS);
    }

    private static void audit(Store target, String actor, String action, String id, String detail) {
        target.audit.add(new Audit(Instant.now(), required(actor, "Actor", 120), action, id, detail));
    }

    private static void queue(Store target, Ticket ticket, String message) {
        enqueue(target, ticket.id(), ticket.smsOnly() ? "SMS" : "WHATSAPP", message);
    }

    private static void enqueue(Store target, String ticketId, String channel, String message) {
        String id = id("N", target.notices.size());
        target.notices.put(id, new Notice(id, ticketId, channel, message, "PENDING"));
    }

    private static String promiseText(Instant promised) {
        return "Ready by " + promised.atZone(SHOP_ZONE)
                .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm z", Locale.ENGLISH)) + ".";
    }

    private static String alertKey(Ticket ticket) {
        return ticket.id() + "@" + ticket.promised();
    }

    private static void write(Path target, Store source) throws IOException {
        if (source.tickets.size() > MAX_ROWS || source.quotes.size() > MAX_ROWS
                || source.notices.size() > MAX_ROWS || source.audit.size() > MAX_ROWS
                || source.payments.size() > MAX_ROWS || source.alerted.size() > MAX_ROWS) {
            throw new IOException("Workshop data exceeded its storage limit.");
        }
        Path staging = Files.createTempFile(target.getParent(), "workshop-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(staging, WRITE);
                 OutputStream buffer = new BufferedOutputStream(Channels.newOutputStream(channel));
                 DataOutputStream out = new DataOutputStream(buffer)) {
                out.writeInt(STORE_MAGIC);
                out.writeInt(STORE_VERSION);
                out.writeInt(source.tickets.size());
                for (Ticket t : source.tickets.values()) {
                    writeStrings(out, t.id(), t.plate(), t.phone(), t.customer(), t.service(),
                            t.photo(), t.state(), t.reason());
                    writeTime(out, t.promised());
                    out.writeLong(t.base());
                    out.writeLong(t.total());
                    out.writeLong(t.paid());
                    out.writeLong(t.version());
                    out.writeBoolean(t.smsOnly());
                }
                out.writeInt(source.quotes.size());
                for (QuoteEntry entry : source.quotes.values()) {
                    Quote q = entry.quote();
                    writeStrings(out, q.id(), q.ticketId(), q.description(), q.state(), q.token());
                    out.writeLong(q.amount());
                    writeTime(out, entry.expires());
                }
                out.writeInt(source.notices.size());
                for (Notice n : source.notices.values()) {
                    writeStrings(out, n.id(), n.ticketId(), n.channel(), n.message(), n.state());
                }
                out.writeInt(source.audit.size());
                for (Audit a : source.audit) {
                    writeTime(out, a.time());
                    writeStrings(out, a.actor(), a.action(), a.target(), a.detail());
                }
                out.writeInt(source.payments.size());
                for (Payment p : source.payments) {
                    writeTime(out, p.time());
                    writeStrings(out, p.ticketId(), p.method(), p.reference());
                    out.writeLong(p.amount());
                }
                out.writeInt(source.alerted.size());
                for (String key : source.alerted) {
                    out.writeUTF(key);
                }
                out.flush();
                channel.force(true);
            }
            Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private static Store read(Path file) throws IOException {
        Store restored = new Store();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != STORE_MAGIC || in.readInt() != STORE_VERSION) {
                throw new IOException("Unsupported workshop data format.");
            }
            for (int count = rowCount(in); count > 0; count--) {
                Ticket t = new Ticket(in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(),
                        in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), readTime(in),
                        in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readBoolean());
                restored.tickets.put(t.id(), t);
            }
            for (int count = rowCount(in); count > 0; count--) {
                String id = in.readUTF();
                String ticket = in.readUTF();
                String description = in.readUTF();
                String state = in.readUTF();
                String token = in.readUTF();
                Quote quote = new Quote(id, ticket, description, in.readLong(), state, token);
                restored.quotes.put(token, new QuoteEntry(quote, readTime(in)));
            }
            for (int count = rowCount(in); count > 0; count--) {
                Notice n = new Notice(in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF());
                restored.notices.put(n.id(), n);
            }
            for (int count = rowCount(in); count > 0; count--) {
                restored.audit.add(new Audit(readTime(in), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF()));
            }
            for (int count = rowCount(in); count > 0; count--) {
                Instant time = readTime(in);
                String ticket = in.readUTF();
                String method = in.readUTF();
                String reference = in.readUTF();
                restored.payments.add(new Payment(time, ticket, in.readLong(), method, reference));
            }
            for (int count = rowCount(in); count > 0; count--) {
                restored.alerted.add(in.readUTF());
            }
            if (in.read() != -1) {
                throw new IOException("Workshop data has trailing bytes.");
            }
        }
        return restored;
    }

    private static int rowCount(DataInputStream in) throws IOException {
        int rows = in.readInt();
        if (rows < 0 || rows > MAX_ROWS) {
            throw new IOException("Invalid workshop data row count.");
        }
        return rows;
    }

    private static void writeStrings(DataOutputStream out, String... values) throws IOException {
        for (String value : values) {
            out.writeUTF(value);
        }
    }

    private static void writeTime(DataOutputStream out, Instant time) throws IOException {
        out.writeLong(time.getEpochSecond());
        out.writeInt(time.getNano());
    }

    private static Instant readTime(DataInputStream in) throws IOException {
        return Instant.ofEpochSecond(in.readLong(), in.readInt());
    }
}
