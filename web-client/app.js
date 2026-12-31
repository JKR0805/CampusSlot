// CampusSlot Mobile-First Client
// Keeps JWT access token strictly in memory (never localStorage); uses HttpOnly refresh cookie.
let accessToken = null;
let currentUser = null;
let activeHold = null;
let activeHoldTimer = null;
let auditNextBeforeId = null;
let cameraStream = null;
let scanLoopActive = false;

// Grouped-lab & live conflict-check state
let cachedLabsWithSeats = [];
let activeSheetLabId = null;
let activeSheetResourceId = null;
let activeSheetResourceType = null;
let selectedSeatId = null;
let activeScheduleBlocks = [];
let myActiveBookings = [];
let activeBookingsScope = "mine";
let lastSmartSearchWindow = null;
let cachedAdminUsers = [];
let cachedAdminRooms = [];

const $ = (id) => document.getElementById(id);

function showToast(msg, kind = "") {
  const el = $("toast");
  el.textContent = msg;
  el.className = "toast" + (kind ? ` ${kind}` : "");
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 4500);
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
  if (["CONFIRMED", "VALID_CHECKED_IN", "COMPLETED", "UNLOCKED"].includes(status)) return "ok";
  if (["PREEMPTED", "REJECTED", "EXPIRED", "CANCELLED", "MAINTENANCE_BLOCK"].includes(status)) return "err";
  return "warn";
}

function toDateInput(date) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, "0");
  const d = String(date.getDate()).padStart(2, "0");
  return `${y}-${m}-${d}`;
}

function toTimeValue(date) {
  return `${String(date.getHours()).padStart(2, "0")}:${String(date.getMinutes()).padStart(2, "0")}`;
}

function format12HourHHMM(hhmm) {
  const [hStr, mStr] = hhmm.split(":");
  const h = Number(hStr);
  const period = h >= 12 ? "PM" : "AM";
  const h12 = h % 12 === 0 ? 12 : h % 12;
  return `${h12}:${mStr} ${period}`;
}

function populateTimeSelect(selectEl, startHour = 9, endHour = 18, stepMins = 15) {
  const opts = [];
  for (let mins = startHour * 60; mins <= endHour * 60; mins += stepMins) {
    const h = String(Math.floor(mins / 60)).padStart(2, "0");
    const m = String(mins % 60).padStart(2, "0");
    const val = `${h}:${m}`;
    opts.push(`<option value="${val}">${format12HourHHMM(val)}</option>`);
  }
  selectEl.innerHTML = opts.join("");
}

function combineDateTimeIso(dateStr, timeStr) {
  return new Date(`${dateStr}T${timeStr}:00`).toISOString();
}

// Compute a valid future 1-hour slot strictly inside 9:00 AM - 6:00 PM local time
function defaultCampusWindow(durationMins = 60) {
  const now = new Date();
  let start = new Date(now.getTime() + 15 * 60000);
  start.setSeconds(0, 0);
  const mins = start.getMinutes();
  const rounded = Math.ceil(mins / 15) * 15;
  start.setMinutes(rounded);

  const openHour = 9;
  const closeHour = 18;
  const endCandidate = new Date(start.getTime() + durationMins * 60000);

  if (start.getHours() < openHour) {
    start.setHours(openHour, 0, 0, 0);
  } else if (endCandidate.getHours() > closeHour || (endCandidate.getHours() === closeHour && endCandidate.getMinutes() > 0) || endCandidate.getDate() !== start.getDate()) {
    start = new Date(start.getFullYear(), start.getMonth(), start.getDate() + 1, openHour, 0, 0, 0);
  }
  const end = new Date(start.getTime() + durationMins * 60000);
  return { start, end };
}

function fmtTime(iso) {
  return new Date(iso).toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit", hour12: true });
}

function fmtTimeRange(startIso, endIso) {
  const s = new Date(startIso);
  const datePart = s.toLocaleDateString("en-US", { month: "short", day: "numeric" });
  return `${datePart}, ${fmtTime(startIso)} - ${fmtTime(endIso)}`;
}

// Populate all 12-hour AM/PM time selects on startup
[
  "labWinStartTime", "labWinEndTime",
  "holdStartTime", "holdEndTime",
  "emptyStartTime", "emptyEndTime",
  "adminMaintStartTime", "adminMaintEndTime",
].forEach((id) => populateTimeSelect($(id), 9, 18, 15));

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

  const isSecurityOnly = user.role === "SECURITY";
  const isStudent = user.role === "STUDENT";
  const canApprove = user.role === "LAB_INCHARGE" || user.role === "ADMIN";
  const canSecurity = user.role === "SECURITY" || user.role === "ADMIN";
  const isAdmin = user.role === "ADMIN";

  // SECURITY sees ONLY the Security Desk (no Explore, Empty Rooms, or Bookings tabs)
  $("appNav").classList.toggle("hidden", isSecurityOnly);
  $("appSection").classList.toggle("no-nav", isSecurityOnly);

  $("navExplore").classList.toggle("hidden", isSecurityOnly);
  $("navEmpty").classList.toggle("hidden", isSecurityOnly);
  $("navBookings").classList.toggle("hidden", isSecurityOnly);
  $("navApprovals").classList.toggle("hidden", !canApprove);
  $("navSecurity").classList.toggle("hidden", !canSecurity);
  $("navAdmin").classList.toggle("hidden", !isAdmin);

  // Tailor Explore tab labels & filter bars for Student vs Staff/Club Rep
  $("navExploreLabel").textContent = isStudent ? "Lab Seats" : "Explore";
  $("exploreTitle").textContent = isStudent ? "Lab seats" : "Find a space";
  $("exploreSub").textContent = isStudent
    ? "Pick a lab to choose a workstation seat. Requests require Lab In-Charge approval (9:00 AM - 6:00 PM, max 2 hrs)."
    : "Book classrooms, labs, and seminar halls during campus hours (9:00 AM - 6:00 PM IST).";
  $("studentLabWindowForm").classList.toggle("hidden", !isStudent);
  $("filterForm").classList.toggle("hidden", isStudent);

  $("approvalsSub").textContent = user.role === "LAB_INCHARGE"
    ? "Review whole-lab and workstation seat requests for your assigned lab."
    : "Review pending requests from students, club reps, and faculty. You can also override lab in-charge decisions below.";
  $("adminOverrideSection").classList.toggle("hidden", !isAdmin);

  // Hide check-in/door-unlock toggle for ADMIN (read-only QR inspection only)
  const checkInRow = $("verifyRecordCheckIn")?.closest("label");
  if (checkInRow) {
    checkInRow.classList.toggle("hidden", user.role !== "SECURITY");
    $("verifyRecordCheckIn").checked = user.role === "SECURITY";
  }

  // Configure Bookings tab scope for LAB_INCHARGE / ADMIN vs regular users
  const hasManagedBookings = user.role === "LAB_INCHARGE" || user.role === "ADMIN";
  $("bookingsScopeTabs").classList.toggle("hidden", !hasManagedBookings);
  if (hasManagedBookings) {
    activeBookingsScope = "managed";
    $("bookingsManagedTab").textContent = user.role === "LAB_INCHARGE" ? "My lab's bookings" : "All campus bookings";
    $("bookingsTitle").textContent = user.role === "LAB_INCHARGE" ? "Lab & personal bookings" : "Campus & personal bookings";
    $("bookingsSub").textContent = user.role === "LAB_INCHARGE"
      ? "View all current and upcoming bookings in your assigned lab, or switch to your own."
      : "View all active and upcoming bookings across campus, or switch to your own.";
    document.querySelectorAll("[data-bookings-scope]").forEach((b) =>
      b.classList.toggle("active", b.dataset.bookingsScope === "managed")
    );
  } else {
    activeBookingsScope = "mine";
    $("bookingsTitle").textContent = "My bookings";
    $("bookingsSub").textContent = "Confirmed reservations include a QR pass for door verification.";
  }

  // Seed sensible 9:00 AM - 6:00 PM windows
  const win = defaultCampusWindow(60);
  $("labWinDate").value = toDateInput(win.start);
  $("labWinStartTime").value = toTimeValue(win.start);
  $("labWinEndTime").value = toTimeValue(win.end);
  $("emptyDate").value = toDateInput(win.start);
  $("emptyStartTime").value = toTimeValue(win.start);
  $("emptyEndTime").value = toTimeValue(win.end);

  if (isSecurityOnly) {
    switchView("security");
  } else {
    refreshMyActiveBookings();
    switchView("explore");
    if (isStudent) loadGroupedLabs();
    else loadResources();
  }
}

async function refreshMyActiveBookings() {
  if (!currentUser || currentUser.role === "SECURITY") return;
  const { ok, data } = await api("/api/v1/bookings/me?size=50");
  if (!ok) return;
  const now = Date.now();
  myActiveBookings = (data.items || []).filter((b) =>
    ["HELD", "PENDING_APPROVAL", "CONFIRMED"].includes(b.status)
    && new Date(b.endTime).getTime() > now
    && (b.status !== "HELD" || !b.holdExpiresAt || new Date(b.holdExpiresAt).getTime() > now)
  );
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
  if (name === "empty") loadEmptyRooms();
  if (name === "bookings") loadMyBookings();
  if (name === "approvals") loadPendingApprovals();
  if (name === "security") loadSecurityRooms();
  if (name === "admin") loadAdminTab(currentAdminTab());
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

// --- Explore, Grouped Lab Seats & Smart Search ---
function renderSkeletons(container, count = 3) {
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
  lastSmartSearchWindow = null;
  if (data.parsedFilters) {
    const f = data.parsedFilters;
    if (f.resourceType) filterPills.push(formatType(f.resourceType));
    if (f.minCapacity) filterPills.push(`${f.minCapacity}+ seats`);
    (f.amenities || []).forEach((a) => filterPills.push(a.replace(/_/g, " ")));
    if (f.startTime && f.endTime) {
      filterPills.push(fmtTimeRange(f.startTime, f.endTime));
      lastSmartSearchWindow = { start: new Date(f.startTime), end: new Date(f.endTime) };
    }
    // Sync visible filter inputs so user sees active filters immediately
    if (currentUser?.role !== "STUDENT") {
      $("filterType").value = ["CLASSROOM", "LAB", "SEMINAR_HALL"].includes(f.resourceType) ? f.resourceType : "";
      $("filterCap").value = f.minCapacity ? String(f.minCapacity) : "";
    }
  }
  meta.innerHTML = `
    <div style="display:flex;align-items:center;justify-content:space-between;gap:0.5rem;flex-wrap:wrap;">
      <strong>${data.fallbackUsed ? "AI parser unavailable - showing keyword matches" : "Matched filters"}</strong>
      <button type="button" class="btn btn-secondary btn-sm" id="clearSmartSearchBtn">Clear</button>
    </div>
    ${filterPills.length ? `<div class="pill-row">${filterPills.map((p) => `<span class="pill">${escapeHtml(p)}</span>`).join("")}</div>` : `<div class="muted">No specific filters extracted - showing available spaces.</div>`}
    ${data.warnings?.length ? `<div class="muted">${data.warnings.map(escapeHtml).join(" · ")}</div>` : ""}
  `;
  $("clearSmartSearchBtn").addEventListener("click", () => {
    $("smartQuery").value = "";
    $("smartMeta").classList.add("hidden");
    lastSmartSearchWindow = null;
    if (currentUser?.role === "STUDENT") {
      loadGroupedLabs();
    } else {
      $("filterType").value = "";
      $("filterCap").value = "";
      loadResources();
    }
  });
  if (currentUser?.role === "STUDENT") {
    if (lastSmartSearchWindow) {
      $("labWinDate").value = toDateInput(lastSmartSearchWindow.start);
      $("labWinStartTime").value = toTimeValue(lastSmartSearchWindow.start);
      $("labWinEndTime").value = toTimeValue(lastSmartSearchWindow.end);
    }
    const matchingIds = new Set((data.results || []).map((r) => r.id));
    await loadGroupedLabs(matchingIds);
  } else {
    renderResources(data.results || []);
  }
});

$("studentLabWindowForm").addEventListener("submit", (e) => {
  e.preventDefault();
  $("smartMeta").classList.add("hidden");
  lastSmartSearchWindow = null;
  loadGroupedLabs();
});

$("filterForm").addEventListener("submit", (e) => {
  e.preventDefault();
  $("smartMeta").classList.add("hidden");
  lastSmartSearchWindow = null;
  loadResources();
});

async function loadGroupedLabs(filterLabIds = null) {
  const listEl = $("resourcesList");
  renderSkeletons(listEl, 2);
  const startIso = combineDateTimeIso($("labWinDate").value, $("labWinStartTime").value);
  const endIso = combineDateTimeIso($("labWinDate").value, $("labWinEndTime").value);
  const params = new URLSearchParams({ start: startIso, end: endIso });
  const { ok, data } = await api(`/api/v1/resources/labs-with-seats?${params}`);
  if (!ok) {
    listEl.innerHTML = "";
    return showToast(data?.detail || "Could not load labs", "err");
  }
  cachedLabsWithSeats = data.labs || [];
  const labsToShow = filterLabIds
    ? cachedLabsWithSeats.filter((l) => filterLabIds.has(l.labId))
    : cachedLabsWithSeats;
  renderGroupedLabs(labsToShow);
}

function renderGroupedLabs(labs) {
  const el = $("resourcesList");
  if (!labs.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>No matching labs</strong>
        <span>Try another time window between 9:00 AM and 6:00 PM.</span>
      </div>`;
    return;
  }
  el.innerHTML = labs.map((lab) => {
    const availClass = lab.labBlocked || lab.availableSeats === 0 ? "err" : "ok";
    const availText = lab.labBlocked
      ? `Lab ${formatType(lab.labBlockingStatus)}`
      : `${lab.availableSeats} / ${lab.totalSeats} seats free`;
    return `
      <article class="resource-row">
        <div class="resource-row-top">
          <div>
            <div class="resource-row-title">${escapeHtml(lab.name)}</div>
            <div class="resource-row-meta">
              <code>${escapeHtml(lab.code)}</code>
              <span class="badge ${availClass} tabular">${escapeHtml(availText)}</span>
              ${lab.inchargeName ? `<span>In-Charge: ${escapeHtml(lab.inchargeName)}</span>` : ""}
            </div>
          </div>
          <button type="button" class="btn btn-primary btn-sm" data-open-lab="${lab.labId}">
            Select seat
          </button>
        </div>
        <div class="seat-dots" aria-label="Workstation availability">
          ${lab.seats.map((s) => `<span class="seat-dot${s.available ? "" : " busy"}" title="${escapeHtml(s.code)} · ${s.available ? "Available" : formatType(s.blockingStatus)}">${escapeHtml(s.label)}</span>`).join("")}
        </div>
        ${lab.amenities?.length ? `<div class="pill-row">${lab.amenities.map((a) => `<span class="pill">${escapeHtml(a.replace(/_/g, " "))}</span>`).join("")}</div>` : ""}
      </article>
    `;
  }).join("");

  el.querySelectorAll("[data-open-lab]").forEach((btn) =>
    btn.addEventListener("click", () => openLabSeatSheet(Number(btn.dataset.openLab)))
  );
}

async function loadResources() {
  const listEl = $("resourcesList");
  renderSkeletons(listEl, 4);
  const params = new URLSearchParams({ bookableOnly: "true", excludeSeats: "true", size: "50" });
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
        <span>Try clearing your room type or minimum capacity filter.</span>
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
            <span class="tabular">${r.capacity} capacity</span>
            ${r.seatCount != null ? `<span class="tabular">${r.seatCount} workstations</span>` : ""}
            ${r.inchargeName ? `<span>In-Charge: ${escapeHtml(r.inchargeName)}</span>` : ""}
          </div>
        </div>
        <button type="button" class="btn btn-secondary btn-sm"
          data-open-res="${r.id}"
          data-res-code="${escapeHtml(r.code)}"
          data-res-name="${escapeHtml(r.name)}"
          data-res-type="${escapeHtml(r.resourceType)}">
          Reserve
        </button>
      </div>
      ${r.amenities?.length ? `<div class="pill-row">${r.amenities.map((a) => `<span class="pill">${escapeHtml(a.replace(/_/g, " "))}</span>`).join("")}</div>` : ""}
    </article>
  `).join("");
  el.querySelectorAll("[data-open-res]").forEach((btn) =>
    btn.addEventListener("click", () => openBookingPanel(
      Number(btn.dataset.openRes), btn.dataset.resCode, btn.dataset.resName, btn.dataset.resType
    ))
  );
}

// --- Read-Only Empty Rooms ---
$("emptyRoomsForm").addEventListener("submit", (e) => {
  e.preventDefault();
  loadEmptyRooms();
});

async function loadEmptyRooms() {
  const el = $("emptyRoomsList");
  renderSkeletons(el, 3);
  const startIso = combineDateTimeIso($("emptyDate").value, $("emptyStartTime").value);
  const endIso = combineDateTimeIso($("emptyDate").value, $("emptyEndTime").value);
  const params = new URLSearchParams({ start: startIso, end: endIso });
  const { ok, data } = await api(`/api/v1/resources/empty-rooms?${params}`);
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not check empty rooms", "err");
  }
  const rooms = data.rooms || [];
  if (!rooms.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>No empty classrooms in this window</strong>
        <span>All classrooms have scheduled classes or reservations during this slot.</span>
      </div>`;
    return;
  }
  el.innerHTML = rooms.map((r) => {
    const freeUntilStr = fmtTime(r.freeUntil);
    return `
      <article class="resource-row">
        <div class="resource-row-top">
          <div>
            <div class="resource-row-title">${escapeHtml(r.name)}</div>
            <div class="resource-row-meta">
              <code>${escapeHtml(r.code)}</code>
              <span class="tabular">${r.capacity} seats</span>
              <span class="badge ${statusBadgeClass(r.lockStatus)}">${escapeHtml(formatType(r.lockStatus))}</span>
            </div>
          </div>
          <span class="badge ok tabular">Free until ${escapeHtml(freeUntilStr)}</span>
        </div>
        ${r.amenities?.length ? `<div class="pill-row">${r.amenities.map((a) => `<span class="pill">${escapeHtml(a.replace(/_/g, " "))}</span>`).join("")}</div>` : ""}
      </article>
    `;
  }).join("");
}

// --- Booking Sheet (Grouped Lab Seat Picker + Room Booking) ---
function openBookingSheet() {
  $("bookingPanel").classList.remove("hidden");
  $("bookingSheetBackdrop").classList.remove("hidden");
}

function closeBookingSheet() {
  activeSheetLabId = null;
  activeSheetResourceId = null;
  activeSheetResourceType = null;
  selectedSeatId = null;
  activeScheduleBlocks = [];
  $("conflictWarningBox").classList.add("hidden");
  $("bookingPanel").classList.add("hidden");
  $("bookingSheetBackdrop").classList.add("hidden");
}

$("closeBookingPanel").addEventListener("click", closeBookingSheet);
$("bookingSheetBackdrop").addEventListener("click", closeBookingSheet);

document.querySelectorAll("[data-duration]").forEach((chip) => {
  chip.addEventListener("click", () => {
    const mins = Number(chip.dataset.duration);
    const dateVal = $("holdDate").value;
    const startVal = $("holdStartTime").value;
    if (!dateVal || !startVal) return;
    const [h, m] = startVal.split(":").map(Number);
    const endTotal = Math.min(18 * 60, h * 60 + m + mins);
    const eh = String(Math.floor(endTotal / 60)).padStart(2, "0");
    const em = String(endTotal % 60).padStart(2, "0");
    $("holdEndTime").value = `${eh}:${em}`;
    if (activeSheetLabId) refreshLabSeatGridInSheet();
    checkLiveConflicts();
  });
});

$("holdDate").addEventListener("change", async () => {
  if (activeSheetLabId) await refreshLabSeatGridInSheet();
  if (activeSheetResourceId) await loadSchedulePreview(activeSheetResourceId);
  checkLiveConflicts();
});

["holdStartTime", "holdEndTime"].forEach((id) => {
  $(id).addEventListener("change", async () => {
    if (activeSheetLabId) await refreshLabSeatGridInSheet();
    checkLiveConflicts();
  });
});

async function openLabSeatSheet(labId) {
  const lab = cachedLabsWithSeats.find((l) => l.labId === labId);
  if (!lab) return;
  activeSheetLabId = labId;
  activeSheetResourceId = labId;
  activeSheetResourceType = "LAB_SEAT";
  selectedSeatId = null;
  openBookingSheet();

  $("bookingPanelTitle").textContent = lab.name;
  $("bookingPanelSub").textContent = `${lab.code}${lab.inchargeName ? ` · In-Charge: ${lab.inchargeName}` : ""}`;
  $("holdResourceId").value = "";
  $("preemptBox").classList.add("hidden");
  $("conflictWarningBox").classList.add("hidden");
  $("seatPickerSection").classList.remove("hidden");
  $("holdPurposeLabel").textContent = "Purpose (optional)";
  $("holdPurpose").required = false;
  $("bookingApprovalNote").classList.remove("hidden");
  $("bookingApprovalNote").innerHTML = `<strong>Lab In-Charge approval required</strong><span>Confirming your hold sends it to ${escapeHtml(lab.inchargeName || "the Lab In-Charge")} for approval. Your QR pass unlocks once approved.</span>`;

  $("holdDate").value = $("labWinDate").value;
  $("holdStartTime").value = $("labWinStartTime").value;
  $("holdEndTime").value = $("labWinEndTime").value;

  renderSeatGrid(lab);
  await Promise.all([loadSchedulePreview(lab.labId), refreshMyActiveBookings()]);
  checkLiveConflicts();
}

async function refreshLabSeatGridInSheet() {
  if (!activeSheetLabId || !$("holdDate").value || !$("holdStartTime").value || !$("holdEndTime").value) return;
  const startIso = combineDateTimeIso($("holdDate").value, $("holdStartTime").value);
  const endIso = combineDateTimeIso($("holdDate").value, $("holdEndTime").value);
  if (new Date(endIso) <= new Date(startIso)) return;
  const { ok, data } = await api(`/api/v1/resources/labs-with-seats?${new URLSearchParams({ start: startIso, end: endIso })}`);
  if (!ok) return;
  cachedLabsWithSeats = data.labs || [];
  const lab = cachedLabsWithSeats.find((l) => l.labId === activeSheetLabId);
  if (lab) renderSeatGrid(lab);
}

function renderSeatGrid(lab) {
  const grid = $("seatGrid");
  $("seatPickerSummary").textContent = lab.labBlocked
    ? `Whole lab ${formatType(lab.labBlockingStatus)}`
    : `${lab.availableSeats} of ${lab.totalSeats} free`;

  const stillFree = lab.seats.find((s) => s.seatId === selectedSeatId && s.available);
  if (!stillFree) {
    const firstFree = lab.seats.find((s) => s.available);
    selectedSeatId = firstFree ? firstFree.seatId : null;
  }
  $("holdResourceId").value = selectedSeatId || "";
  $("holdSubmitBtn").disabled = !selectedSeatId;

  grid.innerHTML = lab.seats.map((s) => `
    <button type="button"
      class="seat-btn${s.seatId === selectedSeatId ? " selected" : ""}"
      data-seat-id="${s.seatId}"
      role="radio"
      aria-checked="${s.seatId === selectedSeatId}"
      ${s.available ? "" : "disabled"}>
      <span>${escapeHtml(s.label)}</span>
      <span class="seat-sub">${s.available ? "Free" : escapeHtml(formatType(s.blockingStatus))}</span>
    </button>
  `).join("");

  grid.querySelectorAll("[data-seat-id]").forEach((btn) => {
    btn.addEventListener("click", () => {
      selectedSeatId = Number(btn.dataset.seatId);
      $("holdResourceId").value = String(selectedSeatId);
      $("holdSubmitBtn").disabled = false;
      grid.querySelectorAll(".seat-btn").forEach((b) => {
        const isSel = Number(b.dataset.seatId) === selectedSeatId;
        b.classList.toggle("selected", isSel);
        b.setAttribute("aria-checked", String(isSel));
      });
      checkLiveConflicts();
    });
  });
}

async function openBookingPanel(resourceId, code, name, resourceType) {
  activeSheetLabId = null;
  activeSheetResourceId = resourceId;
  activeSheetResourceType = resourceType;
  selectedSeatId = null;
  openBookingSheet();
  $("bookingPanelTitle").textContent = name;
  $("bookingPanelSub").textContent = code;
  $("holdResourceId").value = String(resourceId);
  $("holdSubmitBtn").disabled = false;
  $("preemptBox").classList.add("hidden");
  $("conflictWarningBox").classList.add("hidden");
  $("seatPickerSection").classList.add("hidden");

  const needsPurpose = ["CLUB_REP", "FACULTY", "LAB_INCHARGE"].includes(currentUser?.role);
  $("holdPurposeLabel").textContent = needsPurpose ? "Purpose (required)" : "Purpose (optional)";
  $("holdPurpose").required = needsPurpose;

  const noteEl = $("bookingApprovalNote");
  if (currentUser?.role === "ADMIN") {
    noteEl.classList.add("hidden");
  } else if (resourceType === "LAB") {
    noteEl.classList.remove("hidden");
    noteEl.innerHTML = `<strong>Lab In-Charge approval required</strong><span>Confirming your hold sends it to the Lab In-Charge (or Campus Admin) for approval. Your QR pass is issued once approved.</span>`;
  } else {
    noteEl.classList.remove("hidden");
    noteEl.innerHTML = `<strong>Admin approval required</strong><span>Confirming your hold submits it to Campus Admin. Your QR pass is issued upon approval.</span>`;
  }

  const win = lastSmartSearchWindow || defaultCampusWindow(60);
  $("holdDate").value = toDateInput(win.start);
  $("holdStartTime").value = toTimeValue(win.start);
  $("holdEndTime").value = toTimeValue(win.end);

  await Promise.all([loadSchedulePreview(resourceId), refreshMyActiveBookings()]);
  checkLiveConflicts();
}

async function loadSchedulePreview(resourceId) {
  const dateStr = $("holdDate").value;
  const sched = $("scheduleBox");
  sched.innerHTML = `<div class="muted">Loading schedule…</div>`;
  const { ok, data } = await api(`/api/v1/resources/${resourceId}/schedule?date=${dateStr}`);
  if (!ok) {
    activeScheduleBlocks = [];
    sched.innerHTML = `<div class="muted">Schedule unavailable.</div>`;
    return;
  }
  activeScheduleBlocks = data.blocks || [];
  sched.innerHTML = `
    <h3>Schedule · ${escapeHtml(data.date)} (9:00 AM - 6:00 PM)</h3>
    ${activeScheduleBlocks.length
      ? activeScheduleBlocks.map((b) => `
        <div class="schedule-item">
          <div>
            <div class="tabular"><strong>${fmtTime(b.startTime)} - ${fmtTime(b.endTime)}</strong></div>
            <div class="muted">${escapeHtml(b.resourceCode)}${b.bookedByName ? ` · ${escapeHtml(b.bookedByName)}` : ""}</div>
          </div>
          <span class="badge ${statusBadgeClass(b.status)}">${escapeHtml(formatType(b.status))}</span>
        </div>`).join("")
      : `<div class="muted">No active bookings for this day.</div>`}
  `;
}

function checkLiveConflicts() {
  const box = $("conflictWarningBox");
  const btn = $("holdSubmitBtn");
  const dateVal = $("holdDate").value;
  const startVal = $("holdStartTime").value;
  const endVal = $("holdEndTime").value;
  if (!dateVal || !startVal || !endVal) return;

  const startMs = new Date(`${dateVal}T${startVal}:00`).getTime();
  const endMs = new Date(`${dateVal}T${endVal}:00`).getTime();

  if (endMs <= startMs) {
    box.classList.remove("hidden");
    box.innerHTML = `<strong>Invalid time window</strong><span>End time must be after start time.</span>`;
    btn.disabled = true;
    return;
  }

  // 1. Check user self-double-booking across any space (non-Admin)
  if (currentUser && currentUser.role !== "ADMIN") {
    const selfOverlap = myActiveBookings.find((b) =>
      new Date(b.startTime).getTime() < endMs && new Date(b.endTime).getTime() > startMs
    );
    if (selfOverlap) {
      box.classList.remove("hidden");
      box.innerHTML = `<strong>Double booking not allowed</strong><span>You already have an active booking on <code>${escapeHtml(selfOverlap.resourceCode)}</code> (${escapeHtml(fmtTimeRange(selfOverlap.startTime, selfOverlap.endTime))}).</span>`;
      btn.disabled = true;
      return;
    }
  }

  // 2. Check resource-level overlap on top-level room bookings
  if (!activeSheetLabId) {
    const roomOverlap = activeScheduleBlocks.find((b) =>
      new Date(b.startTime).getTime() < endMs && new Date(b.endTime).getTime() > startMs
    );
    if (roomOverlap) {
      const canPreemptLab = activeSheetResourceType === "LAB"
        && ["LAB_INCHARGE", "ADMIN"].includes(currentUser?.role);
      if (canPreemptLab) {
        box.classList.remove("hidden");
        box.innerHTML = `<strong>Existing lab activity</strong><span>Overlaps ${escapeHtml(roomOverlap.resourceCode)} (${escapeHtml(fmtTime(roomOverlap.startTime))} - ${escapeHtml(fmtTime(roomOverlap.endTime))}). Submit to check if student seats can be preempted.</span>`;
        btn.disabled = false;
        return;
      }
      box.classList.remove("hidden");
      box.innerHTML = `<strong>Slot already booked</strong><span>This space is occupied from ${escapeHtml(fmtTime(roomOverlap.startTime))} to ${escapeHtml(fmtTime(roomOverlap.endTime))} (${escapeHtml(formatType(roomOverlap.status))}). Pick another time.</span>`;
      btn.disabled = true;
      return;
    }
  } else if (!selectedSeatId) {
    box.classList.remove("hidden");
    box.innerHTML = `<strong>No seats available</strong><span>All workstations in this lab are occupied for this time window.</span>`;
    btn.disabled = true;
    return;
  }

  box.classList.add("hidden");
  btn.disabled = false;
}

$("holdForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("preemptBox").classList.add("hidden");
  $("conflictWarningBox").classList.add("hidden");
  const resourceId = Number($("holdResourceId").value);
  if (!resourceId) return showToast("Select an available seat first.", "err");
  const startIso = combineDateTimeIso($("holdDate").value, $("holdStartTime").value);
  const endIso = combineDateTimeIso($("holdDate").value, $("holdEndTime").value);
  const purpose = $("holdPurpose").value.trim() || null;

  const btn = $("holdSubmitBtn");
  btn.disabled = true;
  try {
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
      $("conflictWarningBox").classList.remove("hidden");
      $("conflictWarningBox").innerHTML = `<strong>Booking conflict</strong><span>${escapeHtml(data?.detail || "Could not place hold on this slot.")}</span>`;
      if (activeSheetLabId) await refreshLabSeatGridInSheet();
      if (activeSheetResourceId) await loadSchedulePreview(activeSheetResourceId);
      await refreshMyActiveBookings();
      return showToast(data?.detail || "Could not place hold on this slot.", "err");
    }
    closeBookingSheet();
    showActiveHoldBanner(data);
    showToast(`Hold #${data.id} placed. Confirm before it expires.`, "ok");
    await refreshMyActiveBookings();
    if (currentUser?.role === "STUDENT") loadGroupedLabs();
  } finally {
    btn.disabled = false;
  }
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
        <button type="button" class="btn btn-ok btn-sm" id="bannerConfirmBtn">${currentUser?.role === "ADMIN" ? "Confirm" : "Submit for approval"}</button>
        <button type="button" class="btn btn-secondary btn-sm" id="bannerCancelBtn">Release</button>
      </div>
    `;
    $("bannerConfirmBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${booking.id}/confirm`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Confirmation failed", "err");
      clearActiveHold();
      const statusText = r.data.status === "PENDING_APPROVAL"
        ? "Submitted for approval"
        : `Confirmed #${booking.id}`;
      showToast(statusText, "ok");
      if (r.data.qrPassAvailable) openQrModal(booking.id);
      if (currentUser?.role === "STUDENT") loadGroupedLabs();
    };
    $("bannerCancelBtn").onclick = async () => {
      const r = await api(`/api/v1/bookings/${booking.id}/cancel`, { method: "POST" });
      if (!r.ok) return showToast(r.data?.detail || "Release failed", "err");
      clearActiveHold();
      showToast(`Hold #${booking.id} released`, "ok");
      if (currentUser?.role === "STUDENT") loadGroupedLabs();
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

// --- Bookings (My Bookings + Managed Lab/Campus Bookings) ---
document.querySelectorAll("[data-bookings-scope]").forEach((btn) => {
  btn.addEventListener("click", () => {
    activeBookingsScope = btn.dataset.bookingsScope;
    document.querySelectorAll("[data-bookings-scope]").forEach((b) => b.classList.toggle("active", b === btn));
    loadMyBookings();
  });
});

$("refreshBookingsBtn").addEventListener("click", loadMyBookings);
async function loadMyBookings() {
  if (activeBookingsScope === "managed" && ["LAB_INCHARGE", "ADMIN"].includes(currentUser?.role)) {
    return loadManagedBookings();
  }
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
        <span>${currentUser?.role === "STUDENT" ? "Open Lab Seats to reserve a workstation." : "Open Explore to hold a classroom, lab, or seminar hall."}</span>
      </div>`;
    return;
  }
  el.innerHTML = data.items.map((b) => `
    <article class="data-row wide-split">
      <div>
        <div class="data-row-title">${escapeHtml(b.resourceName)} <code class="tabular">#${b.id}</code></div>
        <div class="data-row-meta">
          <code>${escapeHtml(b.resourceCode)}</code>
          ${b.parentResourceCode ? `<span>in <code>${escapeHtml(b.parentResourceCode)}</code></span>` : ""}
          <span class="tabular">${fmtTimeRange(b.startTime, b.endTime)}</span>
          ${b.purpose ? `<span>${escapeHtml(b.purpose)}</span>` : ""}
        </div>
      </div>
      <div class="data-row-meta">
        <span class="badge ${statusBadgeClass(b.status)}">${escapeHtml(formatType(b.status))}</span>
        ${b.checkedInAt ? `<span class="badge ok tabular">In ${fmtTime(b.checkedInAt)}</span>` : ""}
        ${b.checkedOutAt ? `<span class="badge ok tabular">Out ${fmtTime(b.checkedOutAt)}</span>` : ""}
      </div>
      <div class="data-row-actions">
        ${b.status === "HELD" && (!b.holdExpiresAt || new Date(b.holdExpiresAt).getTime() > Date.now()) ? `<button type="button" class="btn btn-ok btn-sm" data-confirm-hold="${b.id}">${currentUser?.role === "ADMIN" ? "Confirm" : "Submit for approval"}</button>` : ""}
        ${b.qrPassAvailable ? `<button type="button" class="btn btn-primary btn-sm" data-qr="${b.id}">QR pass</button>` : ""}
        ${["HELD", "PENDING_APPROVAL", "CONFIRMED"].includes(b.status) ? `<button type="button" class="btn btn-secondary btn-sm" data-cancel="${b.id}">Cancel</button>` : ""}
      </div>
    </article>
  `).join("");
  el.querySelectorAll("[data-confirm-hold]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/bookings/${btn.dataset.confirmHold}/confirm`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Confirmation failed", "err");
    if (activeHold && String(activeHold.id) === String(btn.dataset.confirmHold)) clearActiveHold();
    showToast(r.data.status === "PENDING_APPROVAL" ? "Submitted for approval" : `Confirmed #${btn.dataset.confirmHold}`, "ok");
    if (r.data.qrPassAvailable) openQrModal(btn.dataset.confirmHold);
    await refreshMyActiveBookings();
    loadMyBookings();
  }));
  el.querySelectorAll("[data-qr]").forEach((btn) => btn.addEventListener("click", () => openQrModal(btn.dataset.qr)));
  el.querySelectorAll("[data-cancel]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/bookings/${btn.dataset.cancel}/cancel`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Cancel failed", "err");
    if (activeHold && String(activeHold.id) === String(btn.dataset.cancel)) clearActiveHold();
    showToast("Reservation cancelled", "ok");
    await refreshMyActiveBookings();
    loadMyBookings();
  }));
}

async function loadManagedBookings() {
  const el = $("myBookingsList");
  renderSkeletons(el, 3);
  const { ok, data } = await api("/api/v1/bookings/managed?size=50");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load current bookings", "err");
  }
  if (!data.items?.length) {
    el.innerHTML = `
      <div class="empty-state">
        <strong>No active or upcoming bookings</strong>
        <span>${currentUser?.role === "LAB_INCHARGE" ? "Your assigned lab has no active bookings right now." : "No active campus bookings right now."}</span>
      </div>`;
    return;
  }
  const isAdmin = currentUser?.role === "ADMIN";
  el.innerHTML = data.items.map((b) => {
    const canApprove = b.status === "PENDING_APPROVAL" && (isAdmin || b.userId !== currentUser?.id);
    const canCancel = isAdmin && ["HELD", "PENDING_APPROVAL", "CONFIRMED", "ACADEMIC_BLOCK", "MAINTENANCE_BLOCK"].includes(b.status);
    return `
      <article class="data-row wide-split">
        <div>
          <div class="data-row-title">${escapeHtml(b.resourceName)} <code class="tabular">#${b.id}</code></div>
          <div class="data-row-meta">
            <code>${escapeHtml(b.resourceCode)}</code>
            ${b.parentResourceCode ? `<span>in <code>${escapeHtml(b.parentResourceCode)}</code></span>` : ""}
            <span class="badge role-badge">${escapeHtml(formatType(b.holderRole))}</span>
            <span><strong>${escapeHtml(b.holderName)}</strong> (${escapeHtml(b.holderEmail)})</span>
            <span class="tabular">${fmtTimeRange(b.startTime, b.endTime)}</span>
            ${b.purpose ? `<span>${escapeHtml(b.purpose)}</span>` : ""}
          </div>
        </div>
        <div class="data-row-meta">
          <span class="badge ${statusBadgeClass(b.status)}">${escapeHtml(formatType(b.status))}</span>
          ${b.checkedInAt ? `<span class="badge ok tabular">In ${fmtTime(b.checkedInAt)}</span>` : ""}
          ${b.checkedOutAt ? `<span class="badge ok tabular">Out ${fmtTime(b.checkedOutAt)}</span>` : ""}
        </div>
        <div class="data-row-actions">
          ${canApprove ? `<button type="button" class="btn btn-ok btn-sm" data-managed-approve="${b.id}">Approve</button>` : ""}
          ${canCancel ? `<button type="button" class="btn btn-secondary btn-sm" data-managed-cancel="${b.id}">Cancel</button>` : ""}
        </div>
      </article>
    `;
  }).join("");

  el.querySelectorAll("[data-managed-approve]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/approvals/${btn.dataset.managedApprove}/approve`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Approval failed", "err");
    showToast(`Booking #${btn.dataset.managedApprove} approved`, "ok");
    loadManagedBookings();
  }));
  el.querySelectorAll("[data-managed-cancel]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/bookings/${btn.dataset.managedCancel}/cancel`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Cancel failed", "err");
    showToast(`Booking #${btn.dataset.managedCancel} cancelled`, "ok");
    loadManagedBookings();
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
      ${data.checkedInAt ? `<div><span class="badge ok">Checked in at ${fmtTime(data.checkedInAt)}</span></div>` : `<div><span class="badge role-badge">Ready for door scan</span></div>`}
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
      showToast("Copy unavailable - select the token manually", "err");
    }
  });
  $("qrDialog").showModal();
}

$("closeQrModal").addEventListener("click", () => $("qrDialog").close());
$("qrDialog").addEventListener("click", (e) => {
  if (e.target === $("qrDialog")) $("qrDialog").close();
});

// --- Approvals (Lab In-Charge + Admin, inline rejection) ---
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
        <span>No pending reservation requests need review right now.</span>
      </div>`;
    return;
  }
  el.innerHTML = data.map((p) => `
    <article class="data-row" data-approval-card="${p.bookingId}">
      <div class="data-row-head">
        <div>
          <div class="data-row-title">${escapeHtml(p.purpose || formatType(p.resourceType) + " request")} <code class="tabular">#${p.bookingId}</code></div>
          <div class="data-row-meta">
            <code>${escapeHtml(p.resourceCode)}</code>
            ${p.parentResourceCode ? `<span>in <code>${escapeHtml(p.parentResourceCode)}</code></span>` : ""}
            <span class="badge role-badge">${escapeHtml(formatType(p.requesterRole))}</span>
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
          <input name="reason" required placeholder="e.g. Lab scheduled for internal exam" />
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

  if (currentUser?.role === "ADMIN") {
    loadRecentDecisions();
  }
}

async function loadRecentDecisions() {
  const el = $("recentDecisionsList");
  if (!el) return;
  renderSkeletons(el, 2);
  const { ok, data } = await api("/api/v1/approvals/recent");
  if (!ok) {
    el.innerHTML = "";
    return;
  }
  if (!data.length) {
    el.innerHTML = `<div class="muted">No upcoming approved or rejected bookings yet.</div>`;
    return;
  }
  el.innerHTML = data.map((p) => {
    const isRejected = p.status === "REJECTED";
    return `
      <article class="data-row">
        <div class="data-row-head">
          <div>
            <div class="data-row-title">${escapeHtml(p.purpose || formatType(p.resourceType) + " booking")} <code class="tabular">#${p.bookingId}</code></div>
            <div class="data-row-meta">
              <code>${escapeHtml(p.resourceCode)}</code>
              ${p.parentResourceCode ? `<span>in <code>${escapeHtml(p.parentResourceCode)}</code></span>` : ""}
              <span class="badge ${statusBadgeClass(p.status)}">${escapeHtml(formatType(p.status))}</span>
              <span>${escapeHtml(p.requesterName)}</span>
              <span class="tabular">${fmtTimeRange(p.startTime, p.endTime)}</span>
            </div>
          </div>
          <div class="data-row-actions">
            ${isRejected
              ? `<button type="button" class="btn btn-ok btn-sm" data-ovr-approve="${p.bookingId}">Override: Approve</button>`
              : `<button type="button" class="btn btn-secondary btn-sm" data-ovr-toggle-reject="${p.bookingId}">Override: Reject…</button>`}
          </div>
        </div>
        ${!isRejected ? `
          <form class="inline-reject hidden" data-ovr-reject-form="${p.bookingId}">
            <label class="field">
              <span>Override reason</span>
              <input name="reason" required placeholder="e.g. Priority institutional event" />
            </label>
            <div class="data-row-actions">
              <button type="submit" class="btn btn-danger btn-sm">Confirm override rejection</button>
              <button type="button" class="btn btn-secondary btn-sm" data-ovr-cancel-reject="${p.bookingId}">Cancel</button>
            </div>
          </form>
        ` : ""}
      </article>
    `;
  }).join("");

  el.querySelectorAll("[data-ovr-approve]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/approvals/${btn.dataset.ovrApprove}/approve`, { method: "POST" });
    if (!r.ok) return showToast(r.data?.detail || "Override approval failed", "err");
    showToast(`Overridden: #${btn.dataset.ovrApprove} is now Confirmed`, "ok");
    loadPendingApprovals();
  }));
  el.querySelectorAll("[data-ovr-toggle-reject]").forEach((btn) => btn.addEventListener("click", () => {
    const form = el.querySelector(`[data-ovr-reject-form="${btn.dataset.ovrToggleReject}"]`);
    form.classList.remove("hidden");
    form.querySelector("input").focus();
  }));
  el.querySelectorAll("[data-ovr-cancel-reject]").forEach((btn) => btn.addEventListener("click", () => {
    el.querySelector(`[data-ovr-reject-form="${btn.dataset.ovrCancelReject}"]`).classList.add("hidden");
  }));
  el.querySelectorAll("[data-ovr-reject-form]").forEach((form) => form.addEventListener("submit", async (e) => {
    e.preventDefault();
    const id = form.dataset.ovrRejectForm;
    const reason = form.elements.reason.value.trim();
    if (!reason) return;
    const r = await api(`/api/v1/approvals/${id}/reject`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Override rejection failed", "err");
    showToast(`Overridden: #${id} rejected`, "ok");
    loadPendingApprovals();
  }));
}

// --- Security Desk: Rooms, Door Locks, Check-Out & Camera QR Scanner ---
$("refreshOccupancyBtn").addEventListener("click", loadSecurityRooms);
async function loadSecurityRooms() {
  const el = $("securityRoomsList");
  renderSkeletons(el, 3);
  const { ok, data } = await api("/api/v1/security/rooms");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load rooms", "err");
  }
  if (!data.length) {
    el.innerHTML = `<div class="muted">No active rooms found.</div>`;
    return;
  }
  const isSecurity = currentUser?.role === "SECURITY";
  el.innerHTML = data.map((room) => {
    const isLocked = room.lockStatus === "LOCKED";
    const nextLock = isLocked ? "UNLOCKED" : "LOCKED";
    return `
      <div class="data-row">
        <div class="data-row-head">
          <div>
            <div class="data-row-title">${escapeHtml(room.name)} <code>${escapeHtml(room.code)}</code></div>
            <div class="data-row-meta">
              <span class="badge ${isLocked ? "warn" : "ok"}">${isLocked ? "Locked" : "Unlocked"}</span>
              <span class="badge ${room.currentlyOccupied ? "role-badge" : ""}">${room.currentlyOccupied ? `${room.currentBookings.length} active` : "Vacant"}</span>
            </div>
          </div>
          ${isSecurity ? `
            <button type="button" class="btn btn-secondary btn-sm"
              data-toggle-lock="${room.resourceId}"
              data-next-lock="${nextLock}">
              ${isLocked ? "Unlock" : "Lock"}
            </button>
          ` : ""}
        </div>
        ${room.currentBookings.map((b) => `
          <div class="occupant-line">
            <span>
              <strong>${escapeHtml(b.holderName)}</strong>
              ${b.resourceCode !== room.code ? ` · <code>${escapeHtml(b.resourceCode)}</code>` : ""}
              · <span class="tabular">${fmtTimeRange(b.startTime, b.endTime)}</span>
              ${b.checkedInAt ? ` · <span class="badge ok">Checked in</span>` : ` · <span class="badge warn">${escapeHtml(formatType(b.status))}</span>`}
            </span>
            ${isSecurity && b.status === "CONFIRMED" ? `
              <span class="btn-group">
                <button type="button" class="btn btn-secondary btn-sm" data-checkout="${b.bookingId}" data-lock="false">Check out</button>
                <button type="button" class="btn btn-primary btn-sm" data-checkout="${b.bookingId}" data-lock="true">Check out &amp; lock</button>
              </span>
            ` : ""}
          </div>
        `).join("")}
      </div>
    `;
  }).join("");

  el.querySelectorAll("[data-toggle-lock]").forEach((btn) => btn.addEventListener("click", async () => {
    const r = await api(`/api/v1/security/rooms/${btn.dataset.toggleLock}/lock-status`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ lockStatus: btn.dataset.nextLock }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Could not update lock status", "err");
    showToast(`${r.data.code} marked ${formatType(r.data.lockStatus)}`, "ok");
    loadSecurityRooms();
  }));

  el.querySelectorAll("[data-checkout]").forEach((btn) => btn.addEventListener("click", async () => {
    const lockRoom = btn.dataset.lock === "true";
    const r = await api(`/api/v1/security/bookings/${btn.dataset.checkout}/check-out`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ lockRoom }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Check-out failed", "err");
    showToast(
      `Checked out #${btn.dataset.checkout}${r.data.doorLocked ? ` · ${r.data.doorResourceCode} locked` : ""}`,
      "ok"
    );
    loadSecurityRooms();
  }));
}

$("roomLookupForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const code = $("lookupRoomCode").value.trim().toUpperCase();
  if (!code) return;
  const { ok, data } = await api(`/api/v1/security/rooms/by-code/${encodeURIComponent(code)}/occupancy`);
  if (!ok) return showToast(data?.detail || `Room ${code} not found`, "err");
  $("roomOccupancyDetail").innerHTML = `
    <div class="callout">
      <div>
        <strong>${escapeHtml(data.name)}</strong> (<code>${escapeHtml(data.code)}</code>) -
        <span class="badge ${data.currentlyOccupied ? "warn" : "ok"}">${data.currentlyOccupied ? "Occupied" : "Vacant"}</span>
        <span class="badge ${data.lockStatus === "LOCKED" ? "warn" : "ok"}">${escapeHtml(formatType(data.lockStatus))}</span>
      </div>
      ${data.currentBookings.map((b) => `<div class="muted">Now: <strong>${escapeHtml(b.holderName)}</strong> · <code>${escapeHtml(b.resourceCode)}</code> · ${escapeHtml(formatType(b.status))}</div>`).join("")}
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
    showToast("Clipboard blocked - paste directly into the token field", "err");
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
          showToast("QR scanned - tap Verify pass", "ok");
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
      recordCheckIn: currentUser?.role === "SECURITY" && $("verifyRecordCheckIn").checked,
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
      ${currentUser?.role === "SECURITY" && data.valid && data.booking?.status === "CONFIRMED" ? `
        <div class="btn-group" style="margin-top:0.5rem;">
          <button type="button" class="btn btn-secondary btn-sm" id="verdictCheckOutBtn">Check out</button>
          <button type="button" class="btn btn-primary btn-sm" id="verdictCheckOutLockBtn">Check out &amp; lock door</button>
        </div>` : ""}
    </div>
  `;
  const bindCo = (id, lockRoom) => {
    const b = $(id);
    if (!b) return;
    b.onclick = async () => {
      const r = await api(`/api/v1/security/bookings/${data.booking.bookingId}/check-out`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ lockRoom }),
      });
      if (!r.ok) return showToast(r.data?.detail || "Check-out failed", "err");
      showToast(`Checked out #${data.booking.bookingId}${r.data.doorLocked ? ` · ${r.data.doorResourceCode} locked` : ""}`, "ok");
      box.classList.add("hidden");
      loadSecurityRooms();
    };
  };
  bindCo("verdictCheckOutBtn", false);
  bindCo("verdictCheckOutLockBtn", true);
  loadSecurityRooms();
});

// --- Admin Console ---
function currentAdminTab() {
  const active = document.querySelector("[data-admin-tab].active");
  return active ? active.dataset.adminTab : "users";
}

document.querySelectorAll("[data-admin-tab]").forEach((btn) => {
  btn.addEventListener("click", () => {
    const tab = btn.dataset.adminTab;
    document.querySelectorAll("[data-admin-tab]").forEach((b) => b.classList.toggle("active", b === btn));
    document.querySelectorAll(".admin-panel").forEach((p) => p.classList.toggle("hidden", p.id !== `admin-tab-${tab}`));
    loadAdminTab(tab);
  });
});

function loadAdminTab(tab) {
  if (tab === "users") loadAdminUsers();
  if (tab === "rooms") loadAdminRooms();
  if (tab === "maintenance") loadAdminMaintenanceRooms();
  if (tab === "audit") loadAuditEvents(true);
}

// Admin: Users
$("refreshAdminUsersBtn").addEventListener("click", loadAdminUsers);
async function loadAdminUsers() {
  const el = $("adminUsersList");
  renderSkeletons(el, 3);
  const { ok, data } = await api("/api/v1/admin/users?size=100");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load users", "err");
  }
  cachedAdminUsers = data.items || [];
  const roles = ["STUDENT", "CLUB_REP", "FACULTY", "LAB_INCHARGE", "SECURITY", "ADMIN"];
  el.innerHTML = cachedAdminUsers.map((u) => `
    <div class="data-row">
      <div class="data-row-head">
        <div>
          <div class="data-row-title">${escapeHtml(u.fullName)} ${u.active ? "" : `<span class="badge err">Inactive</span>`}</div>
          <div class="data-row-meta">
            <code>${escapeHtml(u.email)}</code>
            ${u.department ? `<span>${escapeHtml(u.department)}</span>` : ""}
          </div>
        </div>
        <div class="btn-group">
          <select class="inline-select" data-user-role="${u.id}" aria-label="Role for ${escapeHtml(u.email)}">
            ${roles.map((r) => `<option value="${r}"${r === u.role ? " selected" : ""}>${escapeHtml(formatType(r))}</option>`).join("")}
          </select>
          <button type="button" class="btn btn-secondary btn-sm" data-user-active="${u.id}" data-next-active="${!u.active}">
            ${u.active ? "Deactivate" : "Activate"}
          </button>
        </div>
      </div>
    </div>
  `).join("");

  el.querySelectorAll("[data-user-role]").forEach((sel) => sel.addEventListener("change", async () => {
    const r = await api(`/api/v1/admin/users/${sel.dataset.userRole}/role`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ role: sel.value }),
    });
    if (!r.ok) {
      showToast(r.data?.detail || "Role update failed", "err");
      loadAdminUsers();
      return;
    }
    showToast(`Updated role to ${formatType(r.data.role)}`, "ok");
    loadAdminUsers();
  }));

  el.querySelectorAll("[data-user-active]").forEach((btn) => btn.addEventListener("click", async () => {
    const active = btn.dataset.nextActive === "true";
    const r = await api(`/api/v1/admin/users/${btn.dataset.userActive}/active`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ active }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Status update failed", "err");
    showToast(`User ${active ? "activated" : "deactivated"}`, "ok");
    loadAdminUsers();
  }));
}

$("adminCreateUserForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const { ok, data } = await api("/api/v1/admin/users", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      fullName: $("adminUserName").value.trim(),
      email: $("adminUserEmail").value.trim(),
      role: $("adminUserRole").value,
      department: $("adminUserDept").value.trim() || null,
      password: $("adminUserPassword").value,
    }),
  });
  if (!ok) return showToast(data?.detail || "Could not create user", "err");
  showToast(`Created ${formatType(data.role)} account ${data.email}`, "ok");
  $("adminUserName").value = "";
  $("adminUserEmail").value = "";
  loadAdminUsers();
});

// Admin: Rooms & Labs
$("adminRoomType").addEventListener("change", () => {
  $("adminLabExtras").classList.toggle("hidden", $("adminRoomType").value !== "LAB");
});

$("refreshAdminRoomsBtn").addEventListener("click", loadAdminRooms);
async function loadAdminRooms() {
  const el = $("adminRoomsList");
  renderSkeletons(el, 3);
  if (!cachedAdminUsers.length) {
    const uRes = await api("/api/v1/admin/users?size=100");
    if (uRes.ok) cachedAdminUsers = uRes.data.items || [];
  }
  const incharges = cachedAdminUsers.filter((u) => u.active && u.role === "LAB_INCHARGE");
  $("adminRoomIncharge").innerHTML = `<option value="">Unassigned</option>`
    + incharges.map((u) => `<option value="${u.id}">${escapeHtml(u.fullName)} (${escapeHtml(u.email)})</option>`).join("");

  const { ok, data } = await api("/api/v1/admin/resources");
  if (!ok) {
    el.innerHTML = "";
    return showToast(data?.detail || "Could not load rooms", "err");
  }
  cachedAdminRooms = data || [];
  el.innerHTML = cachedAdminRooms.map((r) => `
    <div class="data-row">
      <div class="data-row-head">
        <div>
          <div class="data-row-title">${escapeHtml(r.name)} <code>${escapeHtml(r.code)}</code> ${r.active ? "" : `<span class="badge err">Inactive</span>`}</div>
          <div class="data-row-meta">
            <span>${escapeHtml(formatType(r.resourceType))}</span>
            <span class="tabular">Cap ${r.capacity}</span>
            ${r.seatCount != null ? `<span class="tabular">${r.seatCount} seats</span>` : ""}
            <span class="badge ${r.lockStatus === "LOCKED" ? "warn" : "ok"}">${escapeHtml(formatType(r.lockStatus))}</span>
          </div>
        </div>
        <div class="btn-group">
          ${r.resourceType === "LAB" ? `
            <select class="inline-select" data-lab-incharge="${r.id}" aria-label="In-Charge for ${escapeHtml(r.code)}">
              <option value="">No In-Charge</option>
              ${incharges.map((u) => `<option value="${u.id}"${u.id === r.inchargeUserId ? " selected" : ""}>${escapeHtml(u.fullName)}</option>`).join("")}
            </select>
          ` : ""}
          <button type="button" class="btn btn-secondary btn-sm" data-room-active="${r.id}" data-next-active="${!r.active}">
            ${r.active ? "Deactivate" : "Activate"}
          </button>
        </div>
      </div>
    </div>
  `).join("");

  el.querySelectorAll("[data-lab-incharge]").forEach((sel) => sel.addEventListener("change", async () => {
    const payload = sel.value ? { inchargeUserId: Number(sel.value) } : { clearIncharge: true };
    const r = await api(`/api/v1/admin/resources/${sel.dataset.labIncharge}`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    if (!r.ok) return showToast(r.data?.detail || "Could not assign Lab In-Charge", "err");
    showToast(`Updated in-charge for ${r.data.code}`, "ok");
  }));

  el.querySelectorAll("[data-room-active]").forEach((btn) => btn.addEventListener("click", async () => {
    const active = btn.dataset.nextActive === "true";
    const r = await api(`/api/v1/admin/resources/${btn.dataset.roomActive}`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ active }),
    });
    if (!r.ok) return showToast(r.data?.detail || "Could not update room status", "err");
    showToast(`${r.data.code} ${active ? "activated" : "deactivated"}`, "ok");
    loadAdminRooms();
  }));
}

$("adminCreateRoomForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const type = $("adminRoomType").value;
  const amenities = $("adminRoomAmenities").value
    .split(",").map((s) => s.trim()).filter(Boolean);
  const body = {
    code: $("adminRoomCode").value.trim().toUpperCase(),
    name: $("adminRoomName").value.trim(),
    resourceType: type,
    capacity: Number($("adminRoomCap").value),
    amenities,
  };
  if (type === "LAB") {
    if ($("adminRoomIncharge").value) body.inchargeUserId = Number($("adminRoomIncharge").value);
    if ($("adminRoomSeats").value) body.initialSeatCount = Number($("adminRoomSeats").value);
  }
  const { ok, data } = await api("/api/v1/admin/resources", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!ok) return showToast(data?.detail || "Could not create room", "err");
  showToast(`Created ${data.code}${data.seatCount ? ` with ${data.seatCount} seats` : ""}`, "ok");
  $("adminRoomCode").value = "";
  $("adminRoomName").value = "";
  loadAdminRooms();
});

// Admin: Maintenance Blocks
async function loadAdminMaintenanceRooms() {
  if (!cachedAdminRooms.length) {
    const res = await api("/api/v1/admin/resources");
    if (res.ok) cachedAdminRooms = res.data || [];
  }
  const activeRooms = cachedAdminRooms.filter((r) => r.active);
  $("adminMaintRoom").innerHTML = activeRooms
    .map((r) => `<option value="${r.id}">${escapeHtml(r.code)} - ${escapeHtml(r.name)}</option>`)
    .join("");
  const win = defaultCampusWindow(120);
  if (!$("adminMaintDate").value) {
    $("adminMaintDate").value = toDateInput(win.start);
    $("adminMaintStartTime").value = toTimeValue(win.start);
    $("adminMaintEndTime").value = toTimeValue(win.end);
  }
}

$("adminMaintForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const { ok, data } = await api("/api/v1/admin/maintenance-blocks", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      resourceId: Number($("adminMaintRoom").value),
      startTime: combineDateTimeIso($("adminMaintDate").value, $("adminMaintStartTime").value),
      endTime: combineDateTimeIso($("adminMaintDate").value, $("adminMaintEndTime").value),
      reason: $("adminMaintReason").value.trim(),
    }),
  });
  const el = $("adminMaintResult");
  el.className = `callout${ok ? "" : " callout-danger"}`;
  el.innerHTML = ok
    ? `<strong>Blocked</strong> Maintenance block <code>#${data.id}</code> placed on <code>${escapeHtml(data.resourceCode)}</code>.`
    : `<strong>Could not block</strong> ${escapeHtml(data?.detail || "Check time window and existing bookings.")}`;
});

// Admin: Timetable XML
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

// Admin: Audit Log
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

async function loadRuntimeBanner() {
  try {
    const res = await fetch("/api/v1/public/runtime");
    if (!res.ok) return;
    const info = await res.json();
    const banner = $("demoBanner");
    if (banner && info.demoMode) {
      const hrs = info.demoResetIntervalHours || 12;
      banner.textContent = `Public Demo Environment: seeded data resets automatically every ${hrs} hours`;
      banner.classList.remove("hidden");
    }
  } catch { /* ignore if offline */ }
}

// Load demo banner state and attempt silent refresh on load
loadRuntimeBanner();
tryRefresh();
