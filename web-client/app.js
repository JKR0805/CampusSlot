// CampusSlot Mobile-First Client
// Keeps JWT access token strictly in memory (never localStorage); uses HttpOnly refresh cookie.
let accessToken = null;
let currentUser = null;
let activeHold = null;
let activeHoldTimer = null;
let auditNextBeforeId = null;
let cameraStream = null;
let scanLoopActive = false;

const $ = (id) => document.getElementById(id);

function showToast(msg, kind = "") {
  const el = $("toast");
  el.textContent = msg;
  el.className = "toast" + (kind ? ` ${kind}` : "");
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 4200);
}

function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (c) => (
    { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]
  ));
}

function formatType(t) {
  return String(t || "").replace(/_/g, " ").toLowerCase().replace(/\b\w/g, (m) => m.toUpperCase());
}

function statusBadgeClass(status) {
  if (status === "CONFIRMED" || status === "VALID_CHECKED_IN") return "ok";
  if (["PREEMPTED", "REJECTED", "EXPIRED", "CANCELLED"].includes(status)) return "err";
  return "warn";
}

function toLocalInput(date) {
  return new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}

function fmtTimeRange(startIso, endIso) {
  const s = new Date(startIso);
  const e = new Date(endIso);
  const datePart = s.toLocaleDateString(undefined, { month: "short", day: "numeric" });
  const tOpts = { hour: "2-digit", minute: "2-digit" };
  return `${datePart}, ${s.toLocaleTimeString(undefined, tOpts)} – ${e.toLocaleTimeString(undefined, tOpts)}`;
}

async function api(path, opts = {}, retryOn401 = true) {
  const headers = { ...(opts.headers || {}) };
  if (accessToken) headers["Authorization"] = `Bearer ${accessToken}`;
  const res = await fetch(path, { ...opts, headers, credentials: "same-origin" });
  if (res.status === 401 && retryOn401 && !path.startsWith("/api/v1/auth/")) {
    const refreshed = await tryRefresh();
    if (refreshed) return api(path, opts, false);
  }
  const ct = res.headers.get("content-type") || "";
  const data = res.status === 204 ? null : ct.includes("json") ? await res.json() : await res.text();
  return { ok: res.ok, status: res.status, data };
}

async function tryRefresh() {
  try {
    const res = await fetch("/api/v1/auth/refresh", { method: "POST", credentials: "same-origin" });
    if (!res.ok) return false;
    const data = await res.json();
    setSession(data.accessToken, data.user);
    return true;
  } catch {
    return false;
  }
}

function setSession(token, user) {
  accessToken = token;
  currentUser = user;
  $("authSection").classList.add("hidden");
  $("appSection").classList.remove("hidden");
  $("userBar").classList.remove("hidden");
  $("userInfo").textContent = `${user.fullName} · ${user.email}`;
  $("roleBadge").textContent = formatType(user.role);

  const isFacultyOrAdmin = user.role === "FACULTY" || user.role === "ADMIN";
  const isSecurityOrAdmin = user.role === "SECURITY" || user.role === "ADMIN";
  const isAdmin = user.role === "ADMIN";

  $("navApprovals").classList.toggle("hidden", !isFacultyOrAdmin);
  $("navSecurity").classList.toggle("hidden", !isSecurityOrAdmin);
  $("navAdmin").classList.toggle("hidden", !isAdmin);

  if (user.role === "SECURITY") {
    switchView("security");
  } else {
    switchView("explore");
    loadResources();
  }
}

function clearSession() {
  stopCameraScan();
  accessToken = null;
  currentUser = null;
  activeHold = null;
  if (activeHoldTimer) clearInterval(activeHoldTimer);
  $("activeHoldBanner").classList.add("hidden");
  closeBookingSheet();
  $("appSection").classList.add("hidden");
  $("userBar").classList.add("hidden");
  $("authSection").classList.remove("hidden");
}

function switchView(name) {
  if (name !== "security") stopCameraScan();
  document.querySelectorAll(".nav-btn").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
  document.querySelectorAll(".view-panel").forEach((p) => p.classList.toggle("hidden", p.id !== `view-${name}`));
  if (name === "bookings") loadMyBookings();
  if (name === "approvals") loadPendingApprovals();
  if (name === "security") loadActiveOccupancy();
  if (name === "admin") loadAuditEvents(true);
}

// --- Auth ---
document.querySelectorAll("[data-auth-tab]").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll("[data-auth-tab]").forEach((b) => {
      const isActive = b === btn;
      b.classList.toggle("active", isActive);
      b.setAttribute("aria-selected", String(isActive));
    });
    const isLogin = btn.dataset.authTab === "login";
    $("loginForm").classList.toggle("hidden", !isLogin);
    $("registerForm").classList.toggle("hidden", isLogin);
  });
});

document.querySelectorAll("[data-demo]").forEach((chip) => {
  chip.addEventListener("click", () => {
    $("loginEmail").value = chip.dataset.demo;
    $("loginPassword").value = "Campus@123";
    document.querySelector('[data-auth-tab="login"]').click();
  });
});

$("loginForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const btn = e.submitter;
  if (btn) btn.disabled = true;
  try {
    const { ok, data } = await api("/api/v1/auth/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email: $("loginEmail").value, password: $("loginPassword").value }),
    }, false);
    if (!ok) return showToast(data?.detail || "Could not sign in. Check your email and password.", "err");
    setSession(data.accessToken, data.user);
    showToast(`Signed in as ${formatType(data.user.role)}`, "ok");
  } finally {
    if (btn) btn.disabled = false;
  }
});

$("registerForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const { ok, data } = await api("/api/v1/auth/register", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      fullName: $("regName").value,
      email: $("regEmail").value,
      department: $("regDept").value,
      password: $("regPassword").value,
    }),
  }, false);
  if (!ok) return showToast(data?.detail || "Registration failed", "err");
  showToast("Account created. Sign in with your new credentials.", "ok");
  $("loginEmail").value = $("regEmail").value;
  document.querySelector('[data-auth-tab="login"]').click();
});

$("logoutBtn").addEventListener("click", async () => {
  await api("/api/v1/auth/logout", { method: "POST" }, false);
  clearSession();
});

document.querySelectorAll(".nav-btn").forEach((b) => b.addEventListener("click", () => switchView(b.dataset.view)));

// --- Explore & Smart Search ---
function renderSkeletons(container, count = 4) {
  container.innerHTML = Array.from({ length: count }, () => `<div class="skeleton" aria-hidden="true"></div>`).join("");
}

$("smartSearchForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const q = $("smartQuery").value.trim();
  if (!q) return;
  renderSkeletons($("resourcesList"), 3);
  const { ok, data } = await api("/api/v1/resources/smart-search", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: q }),
  });
  if (!ok) {
    $("resourcesList").innerHTML = "";
    return showToast(data?.detail || "Search failed", "err");
  }
  const meta = $("smartMeta");
  meta.classList.remove("hidden");
  const filterPills = [];
  if (data.parsedFilters) {
    const f = data.parsedFilters;
    if (f.resourceType) filterPills.push(formatType(f.resourceType));
    if (f.minCapacity) filterPills.push(`${f.minCapacity}+ seats`);
    (f.amenities || []).forEach((a) => filterPills.push(a.replace(/_/g, " ")));
    if (f.startTime && f.endTime) filterPills.push(fmtTimeRange(f.startTime, f.endTime));
  }
  meta.innerHTML = `
    <strong>${data.fallbackUsed ? "AI parser unavailable — showing keyword matches" : "Matched filters"}</strong>
    ${filterPills.length ? `<div class="pill-row">${filterPills.map((p) => `<span class="pill">${escapeHtml(p)}</span>`).join("")}</div>` : ""}
    ${data.warnings?.length ? `<div class="muted">${data.warnings.map(escapeHtml).join(" · ")}</div>` : ""}
  `;
  renderResources(data.results || []);
});

$("filterForm").addEventListener("submit", (e) => {
  e.preventDefault();
  $("smartMeta").classList.add("hidden");
  loadResources();
});

async function loadResources() {
  const listEl = $("resourcesList");
  renderSkeletons(listEl, 4);
  const params = new URLSearchParams({ bookableOnly: $("filterBookable").value, size: "50" });
  if ($("filterType").value) params.set("type", $("filterType").value);
  if ($("filterCap").value) params.set("minCapacity", $("filterCap").value);
  const { ok, data } = await api(`/api/v1/resources?${params}`);
  if (!ok) {
    listEl.innerHTML = "";
    return showToast(data?.detail || "Could not load spaces", "err");
  }
  renderResources(data.items || []);
}

function renderResources(items) {
  const el = $("resourcesList");
  if (!items.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>No matching spaces</strong>
        <span>Try switching scope to "Full directory" or widening your filters.</span>
      </div>`;
    return;
  }
  el.innerHTML = items.map((r) => `
    <article class="resource-row">
      <div class="resource-row-top">
        <div>
          <div class="resource-row-title">${escapeHtml(r.name)}</div>
          <div class="resource-row-meta">
            <code>${escapeHtml(r.code)}</code>
            <span>${escapeHtml(formatType(r.resourceType))}</span>
            <span class="tabular">${r.capacity} ${r.capacity === 1 ? "seat" : "seats"}</span>
          </div>
        </div>
        <button type="button" class="btn btn-secondary btn-sm"
          data-open-res="${r.id}"
          data-res-code="${escapeHtml(r.code)}"
          data-res-name="${escapeHtml(r.name)}">
          Reserve
        </button>
      </div>
      ${r.amenities?.length ? `<div class="pill-row">${r.amenities.map((a) => `<span class="pill">${escapeHtml(a.replace(/_/g, " "))}</span>`).join("")}</div>` : ""}
    </article>
  `).join("");
  el.querySelectorAll("[data-open-res]").forEach((btn) =>
    btn.addEventListener("click", () => openBookingPanel(btn.dataset.openRes, btn.dataset.resCode, btn.dataset.resName))
  );
}

// --- Booking Sheet & Hold Timer ---
function openBookingSheet() {
  $("bookingPanel").classList.remove("hidden");
  $("bookingSheetBackdrop").classList.remove("hidden");
}

function closeBookingSheet() {
  $("bookingPanel").classList.add("hidden");
  $("bookingSheetBackdrop").classList.add("hidden");
}

$("closeBookingPanel").addEventListener("click", closeBookingSheet);
$("bookingSheetBackdrop").addEventListener("click", closeBookingSheet);

document.querySelectorAll("[data-duration]").forEach((chip) => {
  chip.addEventListener("click", () => {
    const mins = Number(chip.dataset.duration);
    const startVal = $("holdStart").value;
    if (!startVal) return;
    const start = new Date(startVal);
    $("holdEnd").value = toLocalInput(new Date(start.getTime() + mins * 60000));
  });
});

async function openBookingPanel(resourceId, code, name) {
  openBookingSheet();
  $("bookingPanelTitle").textContent = name;
  $("bookingPanelSub").textContent = code;
  $("holdResourceId").value = resourceId;
  $("preemptBox").classList.add("hidden");

  const start = new Date(Date.now() + 15 * 60000);
  const end = new Date(start.getTime() + 60 * 60000);
  $("holdStart").value = toLocalInput(start);
  $("holdEnd").value = toLocalInput(end);

  const dateStr = toLocalInput(start).slice(0, 10);
  const sched = $("scheduleBox");
  sched.innerHTML = `<div class="muted">Loading schedule…</div>`;
  const { ok, data } = await api(`/api/v1/resources/${resourceId}/schedule?date=${dateStr}`);
  if (!ok) {
    sched.innerHTML = `<div class="muted">Schedule unavailable.</div>`;
    return;
  }
  sched.innerHTML = `
    <h3>Schedule · ${escapeHtml(data.date)}</h3>
    ${data.blocks.length
      ? data.blocks.map((b) => `
        <div class="schedule-item">
          <div>
            <div class="tabular"><strong>${new Date(b.startTime).toLocaleTimeString(undefined, { hour: "2-digit", minute: "2-digit" })} – ${new Date(b.endTime).toLocaleTimeString(undefined, { hour: "2-digit", minute: "2-digit" })}</strong></div>
            <div class="muted">${escapeHtml(b.resourceCode)}${b.bookedByName ? ` · ${escapeHtml(b.bookedByName)}` : ""}</div>
          </div>
          <span class="badge ${statusBadgeClass(b.status)}">${escapeHtml(formatType(b.status))}</span>
        </div>`).join("")
      : `<div class="muted">No active bookings for this day.</div>`}
  `;
}

$("holdForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("preemptBox").classList.add("hidden");
  const startIso = new Date($("holdStart").value).toISOString();
  const endIso = new Date($("holdEnd").value).toISOString();
  const resourceId = Number($("holdResourceId").value);
  const purpose = $("holdPurpose").value.trim() || null;

  const { ok, data } = await api("/api/v1/bookings/holds", {
    method: "POST",
    headers: { "Content-Type": "application/json", "Idempotency-Key": crypto.randomUUID() },
    body: JSON.stringify({ resourceId, startTime: startIso, endTime: endIso, purpose }),
  });

  if (!ok) {
    if (data?.canPreempt && data?.preemptableBookingIds?.length) {
      renderPreemptBox(resourceId, startIso, endIso, purpose, data.preemptableBookingIds);
      return;
    }
    return showToast(data?.detail || "Could not place hold on this slot.", "err");
  }
  closeBookingSheet();
  showActiveHoldBanner(data);
  showToast(`Hold #${data.id} placed. Confirm before it expires.`, "ok");
});

function showActiveHoldBanner(booking) {
  activeHold = booking;
  const banner = $("activeHoldBanner");
  banner.classList.remove("hidden");
  if (activeHoldTimer) clearInterval(activeHoldTimer);

  const render = () => {
    const secs = Math.max(0, Math.floor((new Date(booking.holdExpiresAt).getTime() - Date.now()) / 1000));
    const mm = Math.floor(secs / 60);
    const ss = String(secs % 60).padStart(2, "0");
    banner.innerHTML = `
      <div class="hold-banner-info">
        <span>Hold <strong>#${booking.id}</strong> · ${escapeHtml(booking.resourceCode)}</span>
        <span class="hold-timer">${mm}:${ss} left</span>
      </div>
      <div class="hold-banner-actions">
        <button type="button" class="btn btn-ok btn-sm" id="bannerConfirmBtn">Confirm</button>
        <button type="button" class="btn btn-secondary btn-sm" id="bannerCancelBtn">Release</button>
      </div>
    `;
    $("bannerConfirmBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${booking.id}/confirm`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Confirmation failed", "err");
      clearActiveHold();
      showToast(`Reservation #${booking.id} is now ${formatType(r.data.status)}`, "ok");
      if (r.data.qrPassAvailable) openQrModal(booking.id);
    };
    $("bannerCancelBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${booking.id}/cancel`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Release failed", "err");
      clearActiveHold();
      showToast(`Hold #${booking.id} released`, "ok");
    };
    if (secs === 0) {
      clearInterval(activeHoldTimer);
      banner.classList.add("hidden");
      showToast(`Hold #${booking.id} expired`, "err");
    }
  };
  render();
  activeHoldTimer = setInterval(render, 1000);
}

function clearActiveHold() {
  activeHold = null;
  if (activeHoldTimer) clearInterval(activeHoldTimer);
  $("activeHoldBanner").classList.add("hidden");
}

function renderPreemptBox(resourceId, startTime, endTime, purpose, ids) {
  const box = $("preemptBox");
  box.classList.remove("hidden");
  box.innerHTML = `
    <strong>Student seat conflict(s): <code>${ids.join(", ")}</code></strong>
    <p>Enter a reason to preempt these student seat booking(s) and reserve the whole lab atomically.</p>
    <div class="stack-form">
      <input id="preemptReasonInput" placeholder="e.g. Scheduled lab examination" />
      <button type="button" class="btn btn-danger btn-sm" id="doPreemptBtn">Preempt &amp; book lab</button>
    </div>
  `;
  $("doPreemptBtn").onclick = async () => {
    const reason = $("preemptReasonInput").value.trim();
    if (!reason) return showToast("A preemption reason is required", "err");
    const r = await api("/api/v1/bookings/preempt-and-book", {
      method: "POST",
      headers: { "Content-Type": "application/json", "Idempotency-Key": crypto.randomUUID() },
      body: JSON.stringify({
        resourceId, startTime, endTime, purpose,
        preemptionReason: reason,
        expectedPreemptedBookingIds: ids,
      }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Preemption failed", "err");
    box.classList.add("hidden");
    closeBookingSheet();
    showToast(`Lab confirmed. Preempted seat booking(s): ${r.data.preemptedBookingIds.join(", ")}`, "ok");
    openQrModal(r.data.booking.id);
  };
}

// --- My Bookings & QR Pass ---
$("refreshBookingsBtn").addEventListener("click", loadMyBookings);
async function loadMyBookings() {
  const el = $("myBookingsList");
  renderSkeletons(el, 3);
  const { ok, data } = await api("/api/v1/bookings/me?size=50");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load bookings", "err");
  }
  if (!data.items?.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>No reservations yet</strong>
        <span>Open Explore to hold a room, lab, or individual seat.</span>
      </div>`;
    return;
  }
  el.innerHTML = data.items.map((b) => `
    <article class="data-row wide-split">
      <div>
        <div class="data-row-title">${escapeHtml(b.resourceName)} <code class="tabular">#${b.id}</code></div>
        <div class="data-row-meta">
          <code>${escapeHtml(b.resourceCode)}</code>
          <span class="tabular">${fmtTimeRange(b.startTime, b.endTime)}</span>
          ${b.purpose ? `<span>${escapeHtml(b.purpose)}</span>` : ""}
        </div>
      </div>
      <div class="data-row-meta">
        <span class="badge ${statusBadgeClass(b.status)}">${escapeHtml(formatType(b.status))}</span>
        ${b.checkedInAt ? `<span class="badge ok tabular">Checked in ${new Date(b.checkedInAt).toLocaleTimeString(undefined, { hour: "2-digit", minute: "2-digit" })}</span>` : ""}
      </div>
      <div class="data-row-actions">
        ${b.qrPassAvailable ? `<button type="button" class="btn btn-primary btn-sm" data-qr="${b.id}">QR pass</button>` : ""}
        ${["HELD", "PENDING_APPROVAL", "CONFIRMED"].includes(b.status) ? `<button type="button" class="btn btn-secondary btn-sm" data-cancel="${b.id}">Cancel</button>` : ""}
      </div>
    </article>
  `).join("");
  el.querySelectorAll("[data-qr]").forEach((btn) => btn.addEventListener("click", () => openQrModal(btn.dataset.qr)));
  el.querySelectorAll("[data-cancel]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/bookings/${btn.dataset.cancel}/cancel`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Cancel failed", "err");
    if (activeHold && String(activeHold.id) === String(btn.dataset.cancel)) clearActiveHold();
    showToast("Reservation cancelled", "ok");
    loadMyBookings();
  }));
}

async function openQrModal(bookingId) {
  const { ok, data } = await api(`/api/v1/bookings/${bookingId}/qr-pass`);
  if (!ok) return showToast(data?.detail || "QR pass unavailable", "err");
  $("qrModalBody").innerHTML = `
    <div class="pass-meta">
      <div><strong>${escapeHtml(data.resourceName)}</strong> · <code>${escapeHtml(data.resourceCode)}</code></div>
      <div>Holder: <strong>${escapeHtml(data.holderName)}</strong> (${escapeHtml(data.holderEmail)})</div>
      <div class="tabular">${fmtTimeRange(data.startTime, data.endTime)}</div>
      ${data.checkedInAt ? `<div><span class="badge ok">Checked in at ${new Date(data.checkedInAt).toLocaleTimeString()}</span></div>` : `<div><span class="badge role-badge">Ready for door scan</span></div>`}
    </div>
    <div class="pass-qr-frame">${data.qrSvg}</div>
    <div class="pass-code-box">
      <div>
        <div class="muted">Manual code · #${data.bookingId}</div>
        <div class="pass-manual-code">${escapeHtml(data.manualCode)}</div>
      </div>
      <button type="button" class="btn btn-secondary btn-sm" id="copyQrTokenBtn">Copy token</button>
    </div>
    <div class="muted">Token: <code>${escapeHtml(data.qrToken)}</code></div>
  `;
  $("copyQrTokenBtn").addEventListener("click", async (e) => {
    try {
      await navigator.clipboard.writeText(data.qrToken);
      e.target.textContent = "Copied";
      setTimeout(() => { e.target.textContent = "Copy token"; }, 1800);
    } catch {
      showToast("Copy unavailable — select the token manually", "err");
    }
  });
  $("qrDialog").showModal();
}

$("closeQrModal").addEventListener("click", () => $("qrDialog").close());
$("qrDialog").addEventListener("click", (e) => {
  if (e.target === $("qrDialog")) $("qrDialog").close();
});

// --- Club Approvals (inline rejection, zero window.prompt) ---
$("refreshApprovalsBtn").addEventListener("click", loadPendingApprovals);
async function loadPendingApprovals() {
  const el = $("approvalsList");
  renderSkeletons(el, 2);
  const { ok, data } = await api("/api/v1/approvals/pending");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load approvals", "err");
  }
  if (!data.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>Queue is clear</strong>
        <span>No pending club booking requests need review right now.</span>
      </div>`;
    return;
  }
  el.innerHTML = data.map((p) => `
    <article class="data-row" data-approval-card="${p.bookingId}">
      <div class="data-row-head">
        <div>
          <div class="data-row-title">${escapeHtml(p.purpose || "Club reservation")} <code class="tabular">#${p.bookingId}</code></div>
          <div class="data-row-meta">
            <code>${escapeHtml(p.resourceCode)}</code>
            <span>${escapeHtml(p.requesterName)} (${escapeHtml(p.requesterEmail)})</span>
            <span class="tabular">${fmtTimeRange(p.startTime, p.endTime)}</span>
          </div>
        </div>
      </div>
      <div class="data-row-actions">
        <button type="button" class="btn btn-ok btn-sm" data-approve="${p.bookingId}">Approve</button>
        <button type="button" class="btn btn-secondary btn-sm" data-toggle-reject="${p.bookingId}">Reject…</button>
      </div>
      <form class="inline-reject hidden" data-reject-form="${p.bookingId}">
        <label class="field">
          <span>Rejection reason</span>
          <input name="reason" required placeholder="e.g. Exam week blackout" />
        </label>
        <div class="data-row-actions">
          <button type="submit" class="btn btn-danger btn-sm">Confirm rejection</button>
          <button type="button" class="btn btn-secondary btn-sm" data-cancel-reject="${p.bookingId}">Cancel</button>
        </div>
      </form>
    </article>
  `).join("");

  el.querySelectorAll("[data-approve]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/approvals/${btn.dataset.approve}/approve`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Approval failed", "err");
    showToast(`Request #${btn.dataset.approve} approved`, "ok");
    loadPendingApprovals();
  }));
  el.querySelectorAll("[data-toggle-reject]").forEach((btn) => btn.addEventListener("click", () => {
    const form = el.querySelector(`[data-reject-form="${btn.dataset.toggleReject}"]`);
    form.classList.remove("hidden");
    form.querySelector("input").focus();
  }));
  el.querySelectorAll("[data-cancel-reject]").forEach((btn) => btn.addEventListener("click", () => {
    el.querySelector(`[data-reject-form="${btn.dataset.cancelReject}"]`).classList.add("hidden");
  }));
  el.querySelectorAll("[data-reject-form]").forEach((form) => form.addEventListener("submit", async (e) => {
    e.preventDefault();
    const id = form.dataset.rejectForm;
    const reason = form.elements.reason.value.trim();
    if (!reason) return;
    const r = await api(`/api/v1/approvals/${id}/reject`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Rejection failed", "err");
    showToast(`Request #${id} rejected`, "ok");
    loadPendingApprovals();
  }));
}

// --- Security Desk & Camera QR Scanner ---
$("refreshOccupancyBtn").addEventListener("click", loadActiveOccupancy);
async function loadActiveOccupancy() {
  const el = $("activeOccupancyList");
  const { ok, data } = await api("/api/v1/security/occupancy/active");
  if (!ok) return showToast(data?.detail || "Could not load live occupancy", "err");
  if (!data.length) {
    el.innerHTML = `<div class="muted">No rooms or seats are currently occupied.</div>`;
    return;
  }
  el.innerHTML = data.map((o) => `
    <div class="data-row">
      <div class="data-row-head">
        <div>
          <div class="data-row-title">${escapeHtml(o.holderName)}</div>
          <div class="data-row-meta">
            <code>${escapeHtml(o.resourceCode)}</code>
            <span>${escapeHtml(formatType(o.holderRole))}</span>
            <span class="tabular">${fmtTimeRange(o.startTime, o.endTime)}</span>
          </div>
        </div>
        <span class="badge ${o.checkedInAt ? "ok" : "warn"}">${o.checkedInAt ? "Checked in" : escapeHtml(formatType(o.status))}</span>
      </div>
    </div>
  `).join("");
}

$("roomLookupForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const code = $("lookupRoomCode").value.trim().toUpperCase();
  if (!code) return;
  const { ok, data } = await api(`/api/v1/security/rooms/by-code/${encodeURIComponent(code)}/occupancy`);
  if (!ok) return showToast(data?.detail || `Room ${code} not found`, "err");
  $("roomOccupancyDetail").innerHTML = `
    <div class="callout">
      <div><strong>${escapeHtml(data.name)}</strong> (<code>${escapeHtml(data.code)}</code>) — <span class="badge ${data.currentlyOccupied ? "warn" : "ok"}">${data.currentlyOccupied ? "Occupied" : "Vacant"}</span></div>
      ${data.currentBookings.map((b) => `<div class="muted">Now: <strong>${escapeHtml(b.holderName)}</strong> (${escapeHtml(b.holderEmail)}) · <code>${escapeHtml(b.resourceCode)}</code> · ${escapeHtml(formatType(b.status))}</div>`).join("")}
      ${data.upcomingBookings.map((b) => `<div class="muted tabular">Next: ${escapeHtml(b.holderName)} · ${fmtTimeRange(b.startTime, b.endTime)}</div>`).join("")}
    </div>
  `;
});

$("pasteTokenBtn").addEventListener("click", async () => {
  try {
    const text = await navigator.clipboard.readText();
    if (text) {
      $("verifyToken").value = text.trim();
      showToast("Token pasted", "ok");
    }
  } catch {
    showToast("Clipboard blocked — paste directly into the token field", "err");
  }
});

$("startScanBtn").addEventListener("click", startCameraScan);
$("stopScanBtn").addEventListener("click", stopCameraScan);

async function startCameraScan() {
  if (!("BarcodeDetector" in window)) {
    return showToast("Camera QR scanning requires Chrome/Edge over HTTPS or localhost. Paste token or use manual code.", "err");
  }
  try {
    cameraStream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" } });
    const video = $("cameraVideo");
    video.srcObject = cameraStream;
    await video.play();
    $("cameraScannerBox").classList.remove("hidden");
    const detector = new BarcodeDetector({ formats: ["qr_code"] });
    scanLoopActive = true;
    const tick = async () => {
      if (!scanLoopActive) return;
      try {
        const codes = await detector.detect(video);
        if (codes.length && codes[0].rawValue) {
          $("verifyToken").value = codes[0].rawValue;
          stopCameraScan();
          showToast("QR scanned — tap Verify pass", "ok");
          return;
        }
      } catch { /* ignore single frame errors */ }
      requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  } catch {
    showToast("Camera permission denied or unavailable. Use paste or manual code.", "err");
  }
}

function stopCameraScan() {
  scanLoopActive = false;
  if (cameraStream) {
    cameraStream.getTracks().forEach((t) => t.stop());
    cameraStream = null;
  }
  $("cameraScannerBox").classList.add("hidden");
}

$("verifyQrForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  let expectedResourceId = null;
  const roomCode = $("verifyRoomCode").value.trim().toUpperCase();
  if (roomCode) {
    const lk = await api(`/api/v1/security/rooms/by-code/${encodeURIComponent(roomCode)}/occupancy`);
    if (!lk.ok) return showToast(`Room ${roomCode} not found`, "err");
    expectedResourceId = lk.data.resourceId;
  }
  const { ok, data } = await api("/api/v1/security/verify-qr", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      qrToken: $("verifyToken").value.trim() || null,
      bookingId: $("verifyBookingId").value ? Number($("verifyBookingId").value) : null,
      manualCode: $("verifyManualCode").value.trim() || null,
      expectedResourceId,
      recordCheckIn: $("verifyRecordCheckIn").checked,
    }),
  });
  if (!ok) return showToast(data?.detail || "Verification failed", "err");
  const iconSvg = data.valid
    ? `<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M22 11.08V12a10 10 0 1 1-5.93-9.14"/><polyline points="22 4 12 14.01 9 11.01"/></svg>`
    : `<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="10"/><line x1="15" y1="9" x2="9" y2="15"/><line x1="9" y1="9" x2="15" y2="15"/></svg>`;
  const box = $("verifyResult");
  box.className = `verdict ${data.valid ? "valid" : "invalid"}`;
  box.innerHTML = `
    <div class="verdict-head">${iconSvg}<span>${data.valid ? "Valid pass" : "Invalid pass"}</span> <code>${escapeHtml(data.verdict)}</code></div>
    <div class="verdict-body">
      <div>${escapeHtml(data.reason)}</div>
      ${data.booking ? `<div><strong>${escapeHtml(data.booking.holderName)}</strong> · ${escapeHtml(data.booking.holderEmail)} · ${escapeHtml(formatType(data.booking.holderRole))}</div>` : ""}
      ${data.booking ? `<div>Space: <code>${escapeHtml(data.booking.resourceCode)}</code> · <span class="tabular">${fmtTimeRange(data.booking.startTime, data.booking.endTime)}</span></div>` : ""}
    </div>
  `;
  loadActiveOccupancy();
});

// --- Admin ---
$("timetableForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const { ok, data } = await api("/api/v1/admin/timetables/import", {
    method: "POST",
    headers: { "Content-Type": "application/xml" },
    body: $("timetableXml").value,
  });
  const el = $("timetableResult");
  el.className = `callout${ok ? "" : " callout-danger"}`;
  el.innerHTML = ok
    ? `<strong>Imported</strong> Batch <code>${escapeHtml(data.importBatchId)}</code> created ${data.generatedBlocksCount} academic block(s).`
    : `<strong>Import rejected</strong> ${escapeHtml(data?.detail || "Check XML syntax and conflicts.")}`;
});

$("refreshAuditBtn").addEventListener("click", () => loadAuditEvents(true));
$("loadMoreAuditBtn").addEventListener("click", () => loadAuditEvents(false));
async function loadAuditEvents(reset) {
  if (reset) auditNextBeforeId = null;
  const params = new URLSearchParams({ limit: "25" });
  if (auditNextBeforeId) params.set("beforeId", auditNextBeforeId);
  const { ok, data } = await api(`/api/v1/admin/audit-events?${params}`);
  if (!ok) return showToast(data?.detail || "Could not load audit log", "err");
  const el = $("auditList");
  const rows = (data.items || []).map((a) => `
    <div class="data-row">
      <div class="data-row-head">
        <div>
          <div class="data-row-title"><code>${escapeHtml(a.action)}</code></div>
          <div class="data-row-meta">
            <span>${escapeHtml(formatType(a.actorRole))}${a.actorId ? ` #${a.actorId}` : ""}</span>
            ${a.bookingId ? `<span class="tabular">Booking #${a.bookingId}</span>` : ""}
            ${(a.fromStatus || a.toStatus) ? `<span>${escapeHtml(a.fromStatus || "new")} → ${escapeHtml(a.toStatus || "none")}</span>` : ""}
          </div>
          ${a.reason ? `<div class="muted">${escapeHtml(a.reason)}</div>` : ""}
        </div>
        <span class="mono-inline muted">#${a.id}</span>
      </div>
    </div>
  `).join("");
  if (reset) {
    el.innerHTML = rows || `<div class="muted">No audit events recorded yet.</div>`;
  } else {
    el.insertAdjacentHTML("beforeend", rows);
  }
  auditNextBeforeId = data.nextBeforeId;
  $("loadMoreAuditBtn").classList.toggle("hidden", !auditNextBeforeId);
}

// Attempt silent refresh on load
tryRefresh();
