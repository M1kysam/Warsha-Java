package warsha;

import java.io.Console;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

final class Terminal {
    private static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");
    private final Scanner in = new Scanner(System.in);
    private final Console console = System.console();
    private final Workshop workshop;
    private final Accounts accounts;
    private final Supplier<Path> backup;

    private Terminal(Workshop workshop, Accounts accounts, Supplier<Path> backup) {
        this.workshop = workshop;
        this.accounts = accounts;
        this.backup = backup;
    }

    static void run(Workshop workshop, Accounts accounts, Supplier<Path> backup) {
        try {
            new Terminal(workshop, accounts, backup).menu();
        } catch (NoSuchElementException ignored) {
            System.out.println("\nSession ended.");
        }
    }

    private void menu() {
        System.out.println("Warsha | workshop terminal");
        while (true) {
            String key = null;
            try {
                boolean setup = accounts.needsSetup();
                String user = ask(setup ? "Create owner username (blank exits)" : "Username (blank exits)");
                if (user.isBlank()) return;
                String password = password();
                key = setup ? accounts.setup(user, password) : accounts.login(user, password);
                actions(accounts.session(key));
            } catch (IllegalArgumentException | IllegalStateException | SecurityException ex) {
                message(ex);
            } finally {
                if (key != null) accounts.logout(key);
            }
        }
    }

    private void actions(Accounts.Session session) {
        boolean owner = session.role().equals("OWNER");
        while (Instant.now().isBefore(session.expires())) {
            System.out.println("\n1 Board   2 Intake   3 Status   4 Ready window   5 Extra quote   6 Payment");
            if (owner) System.out.println("7 Summary   8 Audit   9 Outbox   10 Backup   11 Add account");
            System.out.println("0 Sign out");
            try {
                workshop.checkAlerts();
                String actor = session.user();
                switch (ask("Choice")) {
                    case "0" -> { return; }
                    case "1" -> workshop.tickets().forEach(this::show);
                    case "2" -> show(workshop.create(actor, ask("Plate"), ask("Phone"), ask("Customer"),
                            ask("Service"), "", promise(), money("Base EGP"), yes("SMS only (y/N)")));
                    case "3" -> {
                        var ticket = ticket();
                        System.out.println("Statuses " + Workshop.STATES + " | Reasons " + Workshop.REASONS);
                        String state = upper("New status");
                        String reason = upper("Reason code (blank if routine)");
                        boolean override = owner && yes("Owner override (y/N)");
                        show(workshop.move(actor, ticket.id(), ticket.version(), state, reason, override));
                    }
                    case "4" -> {
                        var ticket = ticket();
                        System.out.println("Reasons " + Workshop.REASONS);
                        show(workshop.promise(actor, ticket.id(), ticket.version(), promise(), upper("Reason code")));
                    }
                    case "5" -> {
                        var ticket = ticket();
                        var quote = workshop.quote(actor, ticket.id(), ticket.version(), ask("Extra work"), money("EGP"));
                        System.out.println("Approval path /?approval=" + quote.token());
                        System.out.println("Open the same data folder in browser mode to demonstrate approval.");
                    }
                    case "6" -> {
                        var ticket = ticket();
                        show(workshop.pay(actor, ticket.id(), ticket.version(), money("Payment EGP"),
                                upper("Method (CASH/INSTAPAY/WALLET/CARD/TRANSFER)"), ask("Reference (optional for cash)")));
                    }
                    case "7" -> {
                        ownerOnly(owner);
                        var d = workshop.dashboard();
                        System.out.printf("Active %d | Overdue %d | Ready %d | Collected today %s EGP | Outstanding %s EGP%n",
                                d.active(), d.overdue(), d.ready(), egp(d.collectedToday()), egp(d.outstanding()));
                    }
                    case "8" -> {
                        ownerOnly(owner);
                        workshop.audit().forEach(event -> System.out.printf("%s %s %s %s %s%n",
                                event.time(), event.actor(), event.action(), event.target(), event.detail()));
                    }
                    case "9" -> {
                        ownerOnly(owner);
                        workshop.notices().forEach(notice -> System.out.printf("%s %s %s %s %s%n",
                                notice.id(), notice.ticketId(), notice.channel(), notice.state(), notice.message()));
                        String id = ask("Notice ID (blank returns)");
                        if (!id.isBlank()) workshop.resolveNotice(actor, id, upper("Result (SIMULATED/SENT/FAILED/RETRY)"));
                    }
                    case "10" -> {
                        ownerOnly(owner);
                        System.out.println("Backup: " + backup.get());
                    }
                    case "11" -> {
                        ownerOnly(owner);
                        String user = ask("New username");
                        accounts.add(user, password(), upper("Role (OWNER/DESK)"));
                        System.out.println("Account created");
                    }
                    default -> System.out.println("Choose a listed option.");
                }
            } catch (IllegalArgumentException | IllegalStateException | SecurityException | DateTimeException | ArithmeticException ex) {
                message(ex);
            }
        }
        System.out.println("Session expired.");
    }

    private Workshop.Ticket ticket() {
        var ticket = workshop.ticket(upper("Ticket ID"));
        if (ticket == null) throw new IllegalArgumentException("Ticket unavailable");
        return ticket;
    }

    private void show(Workshop.Ticket ticket) {
        System.out.printf("%s  %s  %-11s  Ready by %s  Balance EGP %s%n", ticket.id(), ticket.plate(),
                ticket.state(), ticket.promised().atZone(CAIRO).toLocalDateTime(), egp(ticket.total() - ticket.paid()));
    }

    private Instant promise() {
        return LocalDateTime.parse(ask("Ready by Cairo time (YYYY-MM-DDTHH:MM)")).atZone(CAIRO).toInstant();
    }

    private long money(String label) {
        String value = ask(label);
        if (!value.matches("[0-9]{1,10}(\\.[0-9]{1,2})?")) throw new IllegalArgumentException("Enter an EGP amount with up to two decimal places");
        return new BigDecimal(value).movePointRight(2).longValueExact();
    }

    private static String egp(long amount) { return BigDecimal.valueOf(amount, 2).toPlainString(); }
    private String upper(String label) { return ask(label).toUpperCase(Locale.ROOT); }
    private boolean yes(String label) { return ask(label).equalsIgnoreCase("y"); }

    private String ask(String label) {
        System.out.print(label + ": ");
        return in.nextLine().strip();
    }

    private String password() {
        if (console == null) return ask("Password (visible in this terminal)");
        char[] secret = console.readPassword("Password: ");
        if (secret == null) throw new NoSuchElementException();
        try { return new String(secret); }
        finally { Arrays.fill(secret, '\0'); }
    }

    private static void ownerOnly(boolean owner) {
        if (!owner) throw new SecurityException("Owner access required");
    }

    private static void message(RuntimeException ex) {
        String msg = ex.getCause() != null ? "Could not save changes" : ex.getMessage();
        System.out.println(msg == null ? "Invalid input" : msg);
    }
}
