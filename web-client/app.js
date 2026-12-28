// CampusSlot Demo Client — keeps JWT access token in memory only (never localStorage)
let accessToken = null;
let currentUser = null;
let activeHoldTimer = null;
let auditNextBeforeId = null;

const $ = (id) => document.getElementById(id);

function showToast(msg, kind = "") {
  const el = $("toast");
  el.textContent = msg;
  el.className = "toast" + (kind ? ` ${kind}` : "");
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 4000);
}

function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (c) => (
    { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]
  ));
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
  const res = await fetch("/api/v1/auth/refresh", { method: "POST", credentials: "same-origin" });
  if (!res.ok) return false;
  const data = await res.json();
  setSession(data.accessToken, data.user);
  return true;
}

function setSession(token, user) {
  accessToken = token;
  currentUser = user;
  $("authSection").classList.add("hidden");
  $("appSection").classList.remove("hidden");
  $("userBar").classList.remove("hidden");
  $("userInfo").textContent = `${user.fullName} (${user.email})`;
  $("roleBadge").textContent = user.role;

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
  accessToken = null;
  currentUser = null;
  if (activeHoldTimer) clearInterval(activeHoldTimer);
  $("appSection").classList.add("hidden");
  $("userBar").classList.add("hidden");
  $("authSection").classList.remove("hidden");
}

function switchView(name) {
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
    document.querySelectorAll("[data-auth-tab]").forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
    const isLogin = btn.dataset.authTab === "login";
    $("loginForm").classList.toggle("hidden", !isLogin);
    $("registerForm").classList.toggle("hidden", isLogin);
  });
});

document.querySelectorAll("[data-demo]").forEach((chip) => {
  chip.addEventListener("click", () => {
    $("loginEmail").value = chip.dataset.demo;
    $("loginPassword").value = "Campus@123";
  });
});

$("loginForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const { ok, data } = await api("/api/v1/auth/login", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: $("loginEmail").value, password: $("loginPassword").value }),
  }, false);
  if (!ok) return showToast(data?.detail || "Login failed", "err");
  setSession(data.accessToken, data.user);
  showToast(`Signed in as ${data.user.role}`, "ok");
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
  showToast("Account created! Sign in now.", "ok");
  $("loginEmail").value = $("regEmail").value;
  document.querySelector('[data-auth-tab="login"]').click();
});

$("logoutBtn").addEventListener("click", async () => {
  await api("/api/v1/auth/logout", { method: "POST" }, false);
  clearSession();
});

document.querySelectorAll(".nav-btn").forEach((b) => b.addEventListener("click", () => switchView(b.dataset.view)));

// --- Resources & Smart Search ---
$("smartSearchForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const q = $("smartQuery").value.trim();
  if (!q) return;
  const { ok, data } = await api("/api/v1/resources/smart-search", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query: q }),
  });
  if (!ok) return showToast(data?.detail || "Search failed", "err");
  const meta = $("smartMeta");
  meta.classList.remove("hidden");
  meta.innerHTML = `
    <strong>${data.fallbackUsed ? "Fallback keyword search used" : "Parsed filters"}</strong>
    ${data.parsedFilters ? `<code>${escapeHtml(JSON.stringify(data.parsedFilters))}</code>` : ""}
    ${data.warnings?.length ? `<div class="meta-line">Warnings: ${data.warnings.map(escapeHtml).join(" | ")}</div>` : ""}
  `;
  renderResources(data.results || []);
});

$("filterForm").addEventListener("submit", (e) => { e.preventDefault(); loadResources(); });

async function loadResources() {
  const params = new URLSearchParams({ bookableOnly: $("filterBookable").value, size: "50" });
  if ($("filterType").value) params.set("type", $("filterType").value);
  if ($("filterCap").value) params.set("minCapacity", $("filterCap").value);
  const { ok, data } = await api(`/api/v1/resources?${params}`);
  if (!ok) return showToast(data?.detail || "Failed to load resources", "err");
  renderResources(data.items || []);
}

function renderResources(items) {
  const el = $("resourcesList");
  if (!items.length) {
    el.innerHTML = `<p class="meta-line">No matching resources found.</p>`;
    return;
  }
  el.innerHTML = items.map((r) => `
    <div class="resource-card">
      <strong>${escapeHtml(r.name)}</strong>
      <div class="meta-line"><code>${escapeHtml(r.code)}</code> · ${escapeHtml(r.resourceType)} · Cap ${r.capacity}</div>
      <div class="pill-row">${(r.amenities || []).map((a) => `<span class="pill">${escapeHtml(a)}</span>`).join("")}</div>
      <button class="btn btn-secondary btn-sm" data-open-res="${r.id}" data-res-code="${escapeHtml(r.code)}" data-res-name="${escapeHtml(r.name)}">
        Reserve / Schedule
      </button>
    </div>
  `).join("");
  el.querySelectorAll("[data-open-res]").forEach((btn) =>
    btn.addEventListener("click", () => openBookingPanel(btn.dataset.openRes, btn.dataset.resCode, btn.dataset.resName))
  );
}

async function openBookingPanel(resourceId, code, name) {
  $("bookingPanel").classList.remove("hidden");
  $("bookingPanelTitle").textContent = `${name} (${code})`;
  $("holdResourceId").value = resourceId;
  $("activeHoldBox").classList.add("hidden");
  $("preemptBox").classList.add("hidden");

  const start = new Date(Date.now() + 3600_000);
  const end = new Date(start.getTime() + 3600_000);
  const toLocalInput = (d) => new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
  $("holdStart").value = toLocalInput(start);
  $("holdEnd").value = toLocalInput(end);

  const dateStr = toLocalInput(start).slice(0, 10);
  const { ok, data } = await api(`/api/v1/resources/${resourceId}/schedule?date=${dateStr}`);
  if (ok) {
    $("scheduleBox").innerHTML = `<h3>Schedule (${escapeHtml(data.date)} · ${escapeHtml(data.timezone)})</h3>` +
      (data.blocks.length
        ? data.blocks.map((b) => `<div class="meta-line">${escapeHtml(b.resourceCode)} · ${escapeHtml(b.status)} · ${new Date(b.startTime).toLocaleTimeString()} - ${new Date(b.endTime).toLocaleTimeString()} ${b.bookedByName ? `(${escapeHtml(b.bookedByName)})` : ""}</div>`).join("")
        : `<div class="meta-line">No active bookings for this day.</div>`);
  }
}

$("closeBookingPanel").addEventListener("click", () => $("bookingPanel").classList.add("hidden"));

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
    return showToast(data?.detail || "Could not create hold", "err");
  }
  showActiveHold(data);
});

function showActiveHold(b) {
  const box = $("activeHoldBox");
  box.classList.remove("hidden");
  if (activeHoldTimer) clearInterval(activeHoldTimer);
  const render = () => {
    const secs = Math.max(0, Math.floor((new Date(b.holdExpiresAt).getTime() - Date.now()) / 1000));
    box.innerHTML = `
      <strong>Hold #${b.id} active</strong> · expires in <code>${Math.floor(secs / 60)}:${String(secs % 60).padStart(2, "0")}</code>
      <div class="chip-row" style="margin-top:0.5rem">
        <button class="btn btn-ok btn-sm" id="confirmHoldBtn">Confirm Booking</button>
        <button class="btn btn-danger btn-sm" id="cancelHoldBtn">Release Hold</button>
      </div>
    `;
    $("confirmHoldBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${b.id}/confirm`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Confirm failed", "err");
      clearInterval(activeHoldTimer);
      box.classList.add("hidden");
      showToast(`Booking #${b.id} is now ${r.data.status}`, "ok");
      if (r.data.qrPassAvailable) openQrModal(b.id);
    };
    $("cancelHoldBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${b.id}/cancel`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Cancel failed", "err");
      clearInterval(activeHoldTimer);
      box.classList.add("hidden");
      showToast(`Hold #${b.id} cancelled`, "ok");
    };
  };
  render();
  activeHoldTimer = setInterval(render, 1000);
}

function renderPreemptBox(resourceId, startTime, endTime, purpose, ids) {
  const box = $("preemptBox");
  box.classList.remove("hidden");
  box.innerHTML = `
    <strong>Student seat conflict(s) detected:</strong> <code>${ids.join(", ")}</code>
    <p class="meta-line">Provide a mandatory reason to atomically preempt these student seat booking(s) and confirm the whole lab:</p>
    <div class="row-form">
      <input id="preemptReasonInput" placeholder="Reason for preemption" />
      <button class="btn btn-danger btn-sm" id="doPreemptBtn">Preempt &amp; Book</button>
    </div>
  `;
  $("doPreemptBtn").onclick = async () => {
    const reason = $("preemptReasonInput").value.trim();
    if (!reason) return showToast("Preemption reason required", "err");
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
    showToast(`Lab booked! Preempted: ${r.data.preemptedBookingIds.join(", ")}`, "ok");
    openQrModal(r.data.booking.id);
  };
}

// --- My Bookings & QR Pass ---
$("refreshBookingsBtn").addEventListener("click", loadMyBookings);
async function loadMyBookings() {
  const { ok, data } = await api("/api/v1/bookings/me?size=50");
  if (!ok) return showToast(data?.detail || "Failed to load bookings", "err");
  const el = $("myBookingsList");
  if (!data.items?.length) { el.innerHTML = `<p class="meta-line">No bookings yet.</p>`; return; }
  el.innerHTML = `<div class="table-wrap"><table><thead><tr>
    <th>ID</th><th>Resource</th><th>Window</th><th>Status</th><th>Check-in</th><th>Actions</th>
  </tr></thead><tbody>` + data.items.map((b) => `
    <tr>
      <td>#${b.id}</td>
      <td><code>${escapeHtml(b.resourceCode)}</code></td>
      <td>${new Date(b.startTime).toLocaleString()} – ${new Date(b.endTime).toLocaleTimeString()}</td>
      <td><span class="badge ${b.status === "CONFIRMED" ? "ok" : b.status === "PREEMPTED" ? "err" : "warn"}">${escapeHtml(b.status)}</span></td>
      <td>${b.checkedInAt ? new Date(b.checkedInAt).toLocaleTimeString() : "—"}</td>
      <td>
        ${b.qrPassAvailable ? `<button class="btn btn-primary btn-sm" data-qr="${b.id}">QR Pass</button>` : ""}
        ${["HELD", "PENDING_APPROVAL", "CONFIRMED"].includes(b.status) ? `<button class="btn btn-secondary btn-sm" data-cancel="${b.id}">Cancel</button>` : ""}
      </td>
    </tr>
  `).join("") + `</tbody></table></div>`;
  el.querySelectorAll("[data-qr]").forEach((btn) => btn.addEventListener("click", () => openQrModal(btn.dataset.qr)));
  el.querySelectorAll("[data-cancel]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/bookings/${btn.dataset.cancel}/cancel`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Cancel failed", "err");
    showToast("Booking cancelled", "ok");
    loadMyBookings();
  }));
}

async function openQrModal(bookingId) {
  const { ok, data } = await api(`/api/v1/bookings/${bookingId}/qr-pass`);
  if (!ok) return showToast(data?.detail || "QR pass unavailable", "err");
  $("qrModalBody").innerHTML = `
    <div class="meta-line"><strong>${escapeHtml(data.resourceName)}</strong> (<code>${escapeHtml(data.resourceCode)}</code>)</div>
    <div class="meta-line">Holder: ${escapeHtml(data.holderName)} · ${escapeHtml(data.holderEmail)}</div>
    <div class="meta-line">Window: ${new Date(data.startTime).toLocaleString()} – ${new Date(data.endTime).toLocaleTimeString()}</div>
    <div class="qr-wrap">${data.qrSvg}</div>
    <div class="meta-line">Booking ID: <code>#${data.bookingId}</code> · Manual Code: <code>${escapeHtml(data.manualCode)}</code></div>
    <div class="meta-line" style="margin-top:0.35rem">Token: <code>${escapeHtml(data.qrToken)}</code></div>
  `;
  $("qrModal").classList.remove("hidden");
}
$("closeQrModal").addEventListener("click", () => $("qrModal").classList.add("hidden"));

// --- Approvals ---
$("refreshApprovalsBtn").addEventListener("click", loadPendingApprovals);
async function loadPendingApprovals() {
  const { ok, data } = await api("/api/v1/approvals/pending");
  if (!ok) return showToast(data?.detail || "Failed to load approvals", "err");
  const el = $("approvalsList");
  if (!data.length) { el.innerHTML = `<p class="meta-line">No pending club requests.</p>`; return; }
  el.innerHTML = data.map((p) => `
    <div class="resource-card" style="margin-bottom:0.6rem">
      <strong>#${p.bookingId} · ${escapeHtml(p.resourceCode)} — ${escapeHtml(p.purpose || "No purpose")}</strong>
      <div class="meta-line">${escapeHtml(p.requesterName)} (${escapeHtml(p.requesterEmail)}) · ${new Date(p.startTime).toLocaleString()}</div>
      <div class="chip-row">
        <button class="btn btn-ok btn-sm" data-approve="${p.bookingId}">Approve</button>
        <button class="btn btn-danger btn-sm" data-reject="${p.bookingId}">Reject</button>
      </div>
    </div>
  `).join("");
  el.querySelectorAll("[data-approve]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/approvals/${btn.dataset.approve}/approve`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Approve failed", "err");
    showToast("Approved!", "ok");
    loadPendingApprovals();
  }));
  el.querySelectorAll("[data-reject]").forEach((btn) => btn.addEventListener("click", async () => {
    const reason = prompt("Rejection reason:");
    if (!reason) return;
    const r = await api(`/api/v1/approvals/${btn.dataset.reject}/reject`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Reject failed", "err");
    showToast("Rejected", "ok");
    loadPendingApprovals();
  }));
}

// --- Security Desk ---
$("refreshOccupancyBtn").addEventListener("click", loadActiveOccupancy);
async function loadActiveOccupancy() {
  const { ok, data } = await api("/api/v1/security/occupancy/active");
  if (!ok) return showToast(data?.detail || "Failed to load occupancy", "err");
  const el = $("activeOccupancyList");
  if (!data.length) { el.innerHTML = `<p class="meta-line">No rooms currently occupied.</p>`; return; }
  el.innerHTML = `<div class="table-wrap"><table><thead><tr>
    <th>Room</th><th>Holder</th><th>Status</th><th>Check-in</th>
  </tr></thead><tbody>` + data.map((o) => `
    <tr>
      <td><code>${escapeHtml(o.resourceCode)}</code></td>
      <td>${escapeHtml(o.holderName)}<div class="meta-line">${escapeHtml(o.holderRole)} · ${escapeHtml(o.purpose || "")}</div></td>
      <td>${escapeHtml(o.status)}</td>
      <td>${o.checkedInAt ? new Date(o.checkedInAt).toLocaleTimeString() : "—"}</td>
    </tr>
  `).join("") + `</tbody></table></div>`;
}

$("roomLookupForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const code = $("lookupRoomCode").value.trim();
  if (!code) return;
  const { ok, data } = await api(`/api/v1/security/rooms/by-code/${encodeURIComponent(code)}/occupancy`);
  if (!ok) return showToast(data?.detail || "Room not found", "err");
  $("roomOccupancyDetail").innerHTML = `
    <div class="smart-meta">
      <strong>${escapeHtml(data.name)}</strong> (<code>${escapeHtml(data.code)}</code>) —
      <span class="badge ${data.currentlyOccupied ? "warn" : "ok"}">${data.currentlyOccupied ? "OCCUPIED" : "VACANT"}</span>
      ${data.currentBookings.map((b) => `<div class="meta-line">Now: <strong>${escapeHtml(b.holderName)}</strong> (${escapeHtml(b.holderEmail)}) · <code>${escapeHtml(b.resourceCode)}</code> · ${escapeHtml(b.status)}</div>`).join("")}
      ${data.upcomingBookings.map((b) => `<div class="meta-line">Next: ${escapeHtml(b.holderName)} · ${new Date(b.startTime).toLocaleTimeString()} (${escapeHtml(b.status)})</div>`).join("")}
    </div>
  `;
});

$("verifyQrForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  let expectedResourceId = null;
  const roomCode = $("verifyRoomCode").value.trim();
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
  const box = $("verifyResult");
  box.className = `verify-result ${data.valid ? "valid" : "invalid"}`;
  box.innerHTML = `
    <strong>${data.valid ? "VALID PASS" : "INVALID PASS"} — <code>${escapeHtml(data.verdict)}</code></strong>
    <div class="meta-line">${escapeHtml(data.reason)}</div>
    ${data.booking ? `<div class="meta-line">Holder: <strong>${escapeHtml(data.booking.holderName)}</strong> (${escapeHtml(data.booking.holderEmail)}) · Room: <code>${escapeHtml(data.booking.resourceCode)}</code></div>` : ""}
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
  el.classList.remove("hidden");
  el.innerHTML = ok
    ? `Imported batch <code>${escapeHtml(data.importBatchId)}</code>: ${data.generatedBlocksCount} academic block(s).`
    : `<strong>Import failed:</strong> ${escapeHtml(data?.detail || "Error")}`;
});

$("refreshAuditBtn").addEventListener("click", () => loadAuditEvents(true));
$("loadMoreAuditBtn").addEventListener("click", () => loadAuditEvents(false));
async function loadAuditEvents(reset) {
  if (reset) auditNextBeforeId = null;
  const params = new URLSearchParams({ limit: "25" });
  if (auditNextBeforeId) params.set("beforeId", auditNextBeforeId);
  const { ok, data } = await api(`/api/v1/admin/audit-events?${params}`);
  if (!ok) return showToast(data?.detail || "Failed to load audit log", "err");
  const el = $("auditList");
  const rowsHtml = (data.items || []).map((a) => `
    <tr>
      <td>#${a.id}</td>
      <td><code>${escapeHtml(a.action)}</code></td>
      <td>${escapeHtml(a.actorRole)} ${a.actorId ? `(#${a.actorId})` : ""}</td>
      <td>${a.bookingId ? `#${a.bookingId}` : "—"}</td>
      <td>${escapeHtml(a.fromStatus || "—")} → ${escapeHtml(a.toStatus || "—")}</td>
      <td>${escapeHtml(a.reason || "")}</td>
    </tr>
  `).join("");
  if (reset) {
    el.innerHTML = `<table><thead><tr><th>ID</th><th>Action</th><th>Actor</th><th>Booking</th><th>Transition</th><th>Reason</th></tr></thead><tbody id="auditBody">${rowsHtml}</tbody></table>`;
  } else {
    $("auditBody").insertAdjacentHTML("beforeend", rowsHtml);
  }
  auditNextBeforeId = data.nextBeforeId;
  $("loadMoreAuditBtn").classList.toggle("hidden", !auditNextBeforeId);
}

// Attempt silent cookie refresh on page load
tryRefresh();
