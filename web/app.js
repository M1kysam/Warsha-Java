"use strict";

const root = document.querySelector("#app");
const toast = document.querySelector("#toast");
const approvalToken = new URLSearchParams(location.search).get("approval");
const escapeChars = { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" };
const html = value => String(value ?? "").replace(/[&<>"']/g, char => escapeChars[char]);
const part = value => encodeURIComponent(value);
const label = value => String(value ?? "").toLowerCase().replace(/_/g, " ")
  .replace(/^\w/, char => char.toUpperCase());
const formatMoney = new Intl.NumberFormat("en-EG", { style: "currency", currency: "EGP" });
const formatDate = new Intl.DateTimeFormat("en", { dateStyle: "medium", timeStyle: "short" });
const money = value => formatMoney.format(Number(value || 0) / 100);
const date = value => value ? formatDate.format(new Date(value)) : "—";
const options = (values, current = "") => values.map(value =>
  `<option value="${html(value)}"${value === current ? " selected" : ""}>${html(label(value))}</option>`
).join("");

let session = null;
let config = { states: [], reasons: [] };
let screen = "board";
let currentTicket;
let selectedId;
let tickets = [];
let filter = { query: "", state: "" };
let toastTimer;
let navigation = 0;

const owner = () => session?.role === "OWNER";
const ticketPath = id => "/api/tickets/" + part(id);
const approvalPath = token => "/api/approval/" + part(token);
const nextStates = {
  QUEUED: ["IN_PROGRESS"], IN_PROGRESS: ["BLOCKED", "READY"], BLOCKED: ["IN_PROGRESS"], READY: ["CLOSED"], CLOSED: []
};
const openWork = ["QUEUED", "IN_PROGRESS", "BLOCKED"];

async function api(path, body) {
  const headers = { Accept: "application/json" };
  const init = { headers, credentials: "same-origin", cache: "no-store" };
  if (body !== undefined) {
    init.method = "POST";
    headers["Content-Type"] = "application/json";
    if (session?.csrf) headers["X-CSRF-Token"] = session.csrf;
    init.body = JSON.stringify(body);
  }
  let response;
  try {
    response = await fetch(path, init);
  } catch {
    throw new Error("Warsha could not reach the workshop server. Check that it is running and try again.");
  }
  const payload = response.status === 204 ? null : await response.json().catch(() => null);
  if (!response.ok) {
    const error = new Error(payload?.error || "Warsha could not complete this request.");
    error.status = response.status;
    throw error;
  }
  return payload;
}

function notify(message) {
  clearTimeout(toastTimer);
  toast.textContent = message;
  toast.hidden = false;
  toastTimer = setTimeout(() => { toast.hidden = true; }, 4400);
}

function brand() {
  return '<div class="brand"><span class="brand-mark" aria-hidden="true">W</span><div><b>Warsha</b><small>Workshop management</small></div></div>';
}

function heading(title, subtitle, actions = "") {
  return `<header class="heading"><div><h1 tabindex="-1">${html(title)}</h1><p class="muted">${html(subtitle)}</p></div>${actions}</header>`;
}

function button(action, text, primary = false, value = "") {
  return `<button type="button" class="btn${primary ? " primary" : ""}" data-action="${action}" data-value="${html(value)}">${html(text)}</button>`;
}

function shell(contents) {
  const links = [["board", "Status board"], ["intake", "New ticket"]];
  if (owner()) links.push(["notices", "Outbox"], ["audit", "Audit log"], ["users", "Staff accounts"]);
  root.innerHTML = `<div class="shell"><aside class="rail">${brand()}
    <nav class="nav" aria-label="Workshop">${links.map(([view, name]) =>
      `<button type="button" data-action="view" data-value="${view}" ${screen === view ? 'aria-current="page"' : ""}>${name}</button>`
    ).join("")}</nav>
    <div class="account"><p><b>${html(session.user)}</b><br><span class="muted">${owner() ? "Owner" : "Front desk"}</span></p>
      <button type="button" class="btn bare" data-action="logout">Sign out</button></div></aside>
    <main id="main" class="main" tabindex="-1">${contents}</main></div>`;
}

function auth(setup) {
  root.innerHTML = `<main id="main" class="auth">
    <section class="auth-story">${brand()}<h2>Workshop operations</h2><p>Track every repair from vehicle intake to customer pickup.</p></section>
    <section class="auth-form">
      <h1>${setup ? "Create your owner account" : "Sign in"}</h1>
      <p class="muted">${setup ? "Create the first account to open this workshop." : "Use your workshop staff account."}</p>
      <form data-form="${setup ? "setup" : "login"}">
        <label>Username<input name="user" required maxlength="32" autocomplete="username" ${setup ? 'minlength="3"' : ""}></label>
        <label>Password<input name="password" type="password" required maxlength="128" autocomplete="${setup ? "new-password" : "current-password"}" ${setup ? 'minlength="12" aria-describedby="password-hint"' : ""}></label>
        ${setup ? '<small id="password-hint" class="muted">Use 12 to 128 characters.</small>' : ""}
        ${submit(setup ? "Create account" : "Sign in")}
      </form>
    </section>
  </main>`;
}

function submit(text) {
  return `<div class="form-error" role="alert" hidden></div><button class="btn primary form-action" type="submit">${html(text)}</button>`;
}

function badge(value, hot = false) {
  const style = hot ? " hot" : ["READY", "APPROVED", "SENT", "SIMULATED"].includes(value) ? " good"
    : ["CLOSED", "DECLINED", "REJECTED"].includes(value) ? " closed" : "";
  return `<span class="badge${style}">${html(label(value))}</span>`;
}

function overdue(ticket) {
  return openWork.includes(ticket.state) && Date.parse(ticket.promised) < Date.now();
}

function board(dashboard) {
  const metrics = dashboard ? `<section class="metrics" aria-label="Daily summary">
    ${[["Active tickets", dashboard.active], ["Overdue", dashboard.overdue], ["Ready for pickup", dashboard.ready],
      ["Collected today", money(dashboard.collectedToday)], ["Outstanding", money(dashboard.outstanding)]].map(([name, value]) =>
      `<div class="metric${name === "Overdue" && value ? " alert" : ""}"><span>${name}</span><strong>${html(value)}</strong></div>`
    ).join("")}</section>` : "";
  shell(heading("Status board", "Find a vehicle, check its promise time, or update its repair.", button("view", "+ New ticket", true, "intake")) +
    metrics + `<div class="filters">
      <input id="ticket-search" type="search" aria-label="Search tickets" placeholder="Search plate, name, phone, or ticket" value="${html(filter.query)}">
      <select id="state-filter" aria-label="Filter by status"><option value="">All statuses</option>${options(config.states, filter.state)}</select>
      ${button("reload", "Refresh")}
    </div>
    <section class="panel flush" id="ticket-results" aria-label="Tickets"></section>`);
  drawRows();
}

function drawRows() {
  const results = document.querySelector("#ticket-results");
  if (!results) return;
  const needle = filter.query.toLowerCase().trim();
  const filtered = tickets.filter(t => (!filter.state || t.state === filter.state)
    && [t.id, t.plate, t.customer, t.phone].some(value => String(value).toLowerCase().includes(needle)));
  if (filtered.length === 0) {
    results.innerHTML = `<p class="empty">${tickets.length ? "No tickets match these filters." : "There are no tickets yet. Open a ticket to start a repair."}</p>`;
    return;
  }
  results.innerHTML = `<table class="ticket-table">
    <thead><tr><th scope="col">Vehicle / ticket</th><th scope="col">Customer</th><th scope="col">Status</th><th scope="col">Promise time</th><th scope="col">Balance</th></tr></thead>
    <tbody>${filtered.map(t => `<tr>
      <td><button class="link-button" type="button" data-action="ticket" data-value="${html(t.id)}">${html(t.plate)}</button><small>${html(t.id)}</small></td>
      <td data-label="Customer">${html(t.customer)}<small>${html(t.phone)}</small></td>
      <td data-label="Status">${badge(t.state, overdue(t))}${t.reason ? `<small>${html(label(t.reason))}</small>` : ""}</td>
      <td data-label="Promise time">${html(date(t.promised))}${overdue(t) ? '<small>Overdue</small>' : ""}</td>
      <td data-label="Balance">${html(money(t.total - t.paid))}</td>
    </tr>`).join("")}</tbody></table>`;
}

function intake() {
  shell(heading("New ticket", "Capture the vehicle and give the customer a pickup estimate.") +
    `<section class="panel"><form data-form="intake">
      <div class="fields">
        <label>Vehicle plate<input name="plate" required maxlength="24" placeholder="ABC 1234"></label>
        <label>Customer name<input name="customer" required maxlength="100"></label>
        <label>Mobile number<input name="phone" type="tel" required maxlength="32" placeholder="+20 …"></label>
        <label>Estimated ready time<input name="promised" type="datetime-local" required></label>
        <label>Starting estimate (EGP)<input name="base" inputmode="decimal" required value="0"></label>
        <label>Vehicle photo (optional)<input name="photo" type="file" accept="image/jpeg,image/png,image/webp"></label>
        <label class="wide">Requested service<textarea name="service" required maxlength="500"></textarea></label>
        <label class="check wide"><input type="checkbox" name="smsOnly"> Customer prefers SMS</label>
      </div>${submit("Open ticket")}</form></section>`);
}

function fact(title, value) {
  return `<div><dt>${html(title)}</dt><dd>${html(value)}</dd></div>`;
}

function photoPath(photo) {
  return /^\/media\/[a-f\d-]+\.(jpg|png|webp)$/i.test(photo || "") ? photo : "";
}

function quoteEntry(q) {
  const url = q.token ? new URL("/?approval=" + part(q.token), location.origin).href : "";
  return `<article class="entry"><p><strong>${html(q.description)}</strong></p>
    <p>${html(money(q.amount))} ${badge(q.state)}</p>
    ${url && q.state === "PENDING" ? `<label>Approval link<input class="share-link" readonly value="${html(url)}"></label>
      <div class="button-row form-action">
        <a class="btn" href="${html(url)}" target="_blank" rel="noopener noreferrer">Open link</a>
        ${button("copy", "Copy link", false, url)}
      </div>` : ""}
  </article>`;
}

function detail(t, quotes) {
  currentTicket = t;
  const photo = photoPath(t.photo);
  const reasons = '<option value="">Select reason</option>' + options(config.reasons);
  const editable = openWork.includes(t.state);
  const pending = quotes.some(quote => quote.state === "PENDING");
  const states = nextStates[t.state] || [];
  shell(heading(t.plate, t.id + " · " + t.customer, button("view", "Back to board", false, "board")) +
    `<div class="columns"><div>
      <section class="panel"><h2>Repair ticket</h2><p>${badge(t.state, overdue(t))} ${overdue(t) ? '<strong>Overdue</strong>' : ""}</p>
        <p>${html(t.service)}</p><dl class="fact-grid">
        ${fact("Customer phone", t.phone)}${fact("Preferred channel", t.smsOnly ? "SMS" : "WhatsApp")}
        ${fact("Estimated ready time", date(t.promised))}${fact("Reason", t.reason ? label(t.reason) : "—")}
        ${fact("Starting estimate", money(t.base))}${fact("Approved total", money(t.total))}
        ${fact("Paid", money(t.paid))}${fact("Balance", money(t.total - t.paid))}</dl>
        ${photo ? `<img class="ticket-photo" src="${html(photo)}" alt="Intake photo of ${html(t.plate)}" loading="lazy">` : ""}
      </section>
      <section class="panel"><h2>Extra work approvals</h2>
        ${quotes.length ? quotes.map(quoteEntry).join("") : '<p class="muted">No approval requests.</p>'}
        ${editable && !pending ? `<form class="entry" data-form="quote"><div class="fields">
          <label>Description<input name="description" required maxlength="500"></label>
          <label>Amount (EGP)<input name="amount" required inputmode="decimal"></label>
        </div>${submit("Request approval")}</form>` : ""}
      </section>
    </div><div>
      ${owner() || states.length ? `<section class="panel"><h2>Update status</h2><form data-form="move">
        <div class="fields">
          <label>Status<select name="state" required><option value="">Select status</option>${options(states)}</select></label>
          <label>Reason<select name="reason">${reasons}</select></label>
          ${owner() ? '<label class="check wide"><input type="checkbox" name="ownerOverride"> Use owner override and record reason</label>' : ""}
        </div>${submit("Save status")}</form>
      </section>` : ""}
      ${editable ? `<section class="panel"><h2>Revise ready time</h2><form data-form="promise">
        <div class="fields"><label>New ready time<input name="promised" type="datetime-local" required></label>
          <label>Reason<input name="reason" required maxlength="250"></label></div>${submit("Save ready time")}</form>
      </section>` : ""}
      ${t.total > t.paid ? `<section class="panel"><h2>Record payment</h2><p class="muted">Record money already received by the workshop.</p>
        <form data-form="pay"><div class="fields">
          <label>Amount received (EGP)<input name="amount" required inputmode="decimal"></label>
          <label>Method<select name="method" required>${options(["CASH", "INSTAPAY", "WALLET", "CARD", "TRANSFER"])}</select></label>
          <label class="wide">Receipt or transaction reference <span class="muted">(required except for cash)</span><input name="reference" maxlength="100"></label>
        </div>${submit("Record payment")}</form></section>` : ""}
      <section class="panel"><h2>Current record</h2><p class="muted">Refresh to see new customer decisions or changes made by staff.</p>${button("reload", "Refresh ticket")}</section>
    </div></div>`);
}

function notices(rows) {
  shell(heading("Outbox", "Review queued WhatsApp and SMS messages. Record the result of a simulated or manual delivery.", button("reload", "Refresh")) +
    (rows.length ? rows.map(n => `<article class="panel">
      <h2>${html(n.channel)} · ${html(n.ticketId)} ${badge(n.state, n.state === "FAILED")}</h2>
      <p>${html(n.message)}</p>
      ${["PENDING", "FAILED"].includes(n.state) ? `<form class="fields" data-form="notice" data-id="${html(n.id)}">
        <label>Delivery result<select name="result" required>${options(n.state === "FAILED" ? ["RETRY"] : ["SIMULATED", "FAILED", "SENT"])}</select></label>
        <div>${submit("Update message")}</div></form>` : ""}
    </article>`).join("") : '<p class="panel empty">There are no messages in the outbox.</p>'));
}

function audit(rows) {
  shell(heading("Audit log", "Review workshop changes and create a backup.", button("backup", "Create backup", true)) +
    (rows.length ? `<div class="panel flush"><table><thead><tr><th scope="col">Time</th><th scope="col">Actor</th><th scope="col">Action</th><th scope="col">Record</th><th scope="col">Details</th></tr></thead>
      <tbody>${rows.map(a => `<tr><td>${html(date(a.time))}</td><td>${html(a.actor)}</td>
      <td>${html(label(a.action))}</td><td>${html(a.target)}</td><td>${html(a.detail)}</td></tr>`).join("")}</tbody></table></div>`
    : '<p class="panel empty">No audit entries have been recorded.</p>'));
}

function users(rows) {
  shell(heading("Staff accounts", "Create separate accounts for staff who use this workshop.") +
    `<div class="columns">
      <section class="panel"><h2>Accounts</h2>${rows.map(u => `<div class="entry"><strong>${html(u.user)}</strong> · ${u.role === "OWNER" ? "Owner" : "Front desk"}</div>`).join("")}</section>
      <section class="panel"><h2>Add account</h2><form data-form="staff"><div class="fields">
        <label>Username<input name="user" required minlength="3" maxlength="32" autocomplete="off"></label>
        <label>Role<select name="role"><option value="DESK">Front desk</option><option value="OWNER">Owner</option></select></label>
        <label class="wide">Password <span class="muted">12 to 128 characters</span><input name="password" type="password" required minlength="12" maxlength="128" autocomplete="new-password"></label>
      </div>${submit("Create staff account")}</form></section>
    </div>`);
}

function customerApproval(quote, error) {
  root.innerHTML = `<main id="main" class="approval">${brand()}<section class="panel">
    <h1>Extra repair work</h1>
    ${error ? `<p role="alert">${html(error)}</p>` : `<p>Repair ticket ${html(quote.ticketId)}</p>
      <h2>${html(quote.description)}</h2><p><strong>${html(money(quote.amount))}</strong> ${badge(quote.state)}</p>
      ${quote.state === "PENDING" ? `<form data-form="approval"><p>Tell the workshop whether to proceed with this work.</p>
        <div class="form-error" role="alert" hidden></div><div class="button-row">
          <button class="btn primary" type="submit" value="yes">Approve work</button>
          <button class="btn" type="submit" value="no">Decline work</button>
        </div></form>` : '<p>Your workshop can see the decision on this request.</p>'}`}
  </section></main>`;
}

async function render(view, id, focus = true) {
  const request = ++navigation;
  try {
    if (view === "board") {
      const [rows, summary] = await Promise.all([api("/api/tickets"), owner() ? api("/api/dashboard") : null]);
      if (request !== navigation) return;
      screen = view;
      tickets = rows;
      board(summary);
    } else if (view === "intake") {
      screen = view;
      intake();
    } else if (view === "ticket") {
      const { ticket, quotes } = await api(ticketPath(id));
      if (request !== navigation) return;
      screen = view;
      selectedId = id;
      detail(ticket, quotes);
    } else {
      const rows = await api("/api/" + view);
      if (request !== navigation) return;
      screen = view;
      ({ notices, audit, users })[view](rows);
    }
    if (focus) document.querySelector("#main h1")?.focus();
  } catch (error) {
    if (request !== navigation) return;
    if (error.status === 401) {
      session = null;
      auth(false);
    } else if (!document.querySelector(".shell")) {
      shell(heading("Workshop unavailable", error.message, button("view", "Retry", true, view)));
    }
    notify(error.message);
  }
}

function amount(value) {
  const input = String(value).trim();
  const match = /^(\d{1,10})(?:\.(\d{1,2}))?$/.exec(input);
  if (!match) throw new Error("Enter an amount with up to two decimal places, such as 125.50.");
  return Number(match[1]) * 100 + Number((match[2] || "").padEnd(2, "0"));
}

function instant(value) {
  const result = new Date(value);
  if (Number.isNaN(result.getTime())) throw new Error("Choose a valid ready time.");
  return result.toISOString();
}

function readPhoto(file) {
  if (!file?.size) return Promise.resolve("");
  if (!["image/jpeg", "image/png", "image/webp"].includes(file.type) || file.size > 1024 * 1024) {
    throw new Error("Choose a JPEG, PNG, or WebP photo of 1 MB or less.");
  }
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(new Error("Warsha could not read that photo."));
    reader.readAsDataURL(file);
  });
}

async function submitForm(form, clicked) {
  const fields = Object.fromEntries(new FormData(form));
  const type = form.dataset.form;
  if (type === "login" || type === "setup") {
    session = await api("/api/" + type, fields);
    config = await api("/api/config");
    await render("board");
    return;
  }
  if (type === "approval") {
    if (!["yes", "no"].includes(clicked?.value)) throw new Error("Choose whether to approve or decline the work.");
    const quote = await api(approvalPath(approvalToken), { approved: clicked?.value === "yes" });
    customerApproval(quote);
    document.querySelector("#main h1").setAttribute("tabindex", "-1");
    document.querySelector("#main h1").focus();
    return;
  }
  if (type === "intake") {
    const ticket = await api("/api/tickets", {
      ...fields, base: amount(fields.base), promised: instant(fields.promised),
      smsOnly: fields.smsOnly === "on", photo: await readPhoto(fields.photo)
    });
    await render("ticket", ticket.id);
    notify("Ticket opened");
    return;
  }
  if (type === "notice") {
    await api("/api/notices/" + part(form.dataset.id), fields);
    await render("notices");
    notify("Message updated");
    return;
  }
  if (type === "staff") {
    await api("/api/users", fields);
    await render("users");
    notify("Staff account created");
    return;
  }
  const payload = { ...fields, version: currentTicket.version };
  if (type === "move") payload.ownerOverride = fields.ownerOverride === "on";
  if (type === "promise") payload.promised = instant(fields.promised);
  if (type === "pay" || type === "quote") payload.amount = amount(fields.amount);
  const ticketId = currentTicket.id;
  await api(ticketPath(ticketId) + "/" + type, payload);
  if (screen === "ticket" && selectedId === ticketId) await render("ticket", ticketId);
  notify(({ move: "Status saved", promise: "Ready time saved", pay: "Payment recorded", quote: "Approval requested" })[type]);
}

root.addEventListener("input", event => {
  if (event.target.id === "ticket-search") {
    filter.query = event.target.value;
    drawRows();
  }
});
root.addEventListener("change", event => {
  if (event.target.id === "state-filter") {
    filter.state = event.target.value;
    drawRows();
  }
  const form = event.target.form;
  if (form?.dataset.form === "move") {
    const state = form.elements.namedItem("state");
    const override = form.elements.namedItem("ownerOverride")?.checked;
    if (event.target.name === "ownerOverride") {
      const states = override ? config.states.filter(value => value !== currentTicket.state) : nextStates[currentTicket.state] || [];
      state.innerHTML = '<option value="">Select status</option>' + options(states, state.value);
    }
    form.elements.namedItem("reason").required = Boolean(override) || state.value === "BLOCKED";
  }
  if (form?.dataset.form === "pay" && event.target.name === "method") {
    form.elements.namedItem("reference").required = event.target.value !== "CASH";
  }
});

root.addEventListener("submit", async event => {
  const form = event.target.closest("form[data-form]");
  if (!form) return;
  event.preventDefault();
  if (form.dataset.busy) return;
  const errorBox = form.querySelector(".form-error");
  const buttons = form.querySelectorAll('button[type="submit"]');
  errorBox.hidden = true;
  form.dataset.busy = "true";
  buttons.forEach(button => { button.disabled = true; });
  try {
    await submitForm(form, event.submitter);
  } catch (error) {
    if (error.status === 401 && session) {
      session = null;
      auth(false);
      notify(error.message);
    } else {
      errorBox.textContent = error.message + (error.status === 409 && screen === "ticket" ? " Refresh the ticket before retrying." : "");
      errorBox.hidden = false;
    }
  } finally {
    delete form.dataset.busy;
    buttons.forEach(button => { button.disabled = false; });
  }
});

root.addEventListener("click", async event => {
  const control = event.target.closest("button[data-action]");
  if (!control) return;
  const { action, value } = control.dataset;
  if (action === "view" || action === "ticket" || action === "reload") {
    await (action === "view" ? render(value) : action === "ticket" ? render("ticket", value) : render(screen, selectedId));
    return;
  }
  control.disabled = true;
  try {
    if (action === "logout") {
      await api("/api/logout", {});
      ++navigation;
      session = null;
      tickets = [];
      currentTicket = null;
      selectedId = null;
      filter = { query: "", state: "" };
      toast.hidden = true;
      auth(false);
    } else if (action === "copy") {
      if (!navigator.clipboard) throw new Error("Select the approval link and copy it manually.");
      await navigator.clipboard.writeText(value);
      notify("Approval link copied");
    } else if (action === "backup") {
      const { file } = await api("/api/backup", {});
      notify("Backup created: " + file);
    }
  } catch (error) {
    notify(error.message);
  } finally {
    control.disabled = false;
  }
});

async function start() {
  if (approvalToken !== null) {
    try {
      customerApproval(await api(approvalPath(approvalToken)));
    } catch (error) {
      customerApproval(null, error.message);
    }
    return;
  }
  try {
    session = await api("/api/session");
    config = await api("/api/config");
    await render("board", null, false);
  } catch (error) {
    try {
      const { required } = await api("/api/setup");
      auth(required);
    } catch {
      auth(false);
      notify(error.message);
    }
  }
}

start();
