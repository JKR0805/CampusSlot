import { chromium } from "playwright";
import fs from "node:fs";
import path from "node:path";

const BASE_URL = process.env.BASE_URL || "http://localhost:3000";
const OUT_DIR = path.resolve("screenshots");
fs.mkdirSync(OUT_DIR, { recursive: true });

const VIEWPORTS = [
  { name: "mobile", width: 390, height: 844, isMobile: true, hasTouch: true },
  { name: "mobile-sm", width: 360, height: 780, isMobile: true, hasTouch: true },
  { name: "desktop", width: 1280, height: 800, isMobile: false, hasTouch: false },
];

async function auditPage(page, vp, label) {
  await page.waitForTimeout(300);
  const metrics = await page.evaluate((isMobile) => {
    const vw = window.innerWidth;
    const sw = document.documentElement.scrollWidth;
    const issues = [];

    if (sw > vw + 1) {
      issues.push(`HORIZONTAL_OVERFLOW: scrollWidth=${sw} > innerWidth=${vw}`);
    }

    const visible = (el) => {
      const style = window.getComputedStyle(el);
      if (style.display === "none" || style.visibility === "hidden" || parseFloat(style.opacity) === 0) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };

    // Check elements overflowing right edge (excluding intentionally horizontal-scroll strips)
    const overflowEls = [];
    document.querySelectorAll("button, input, select, textarea, article, .surface-block, .nav-btn, .seat-btn, .data-row, .resource-row").forEach((el) => {
      if (!visible(el)) return;
      if (el.closest(".admin-tabs")) return;
      const r = el.getBoundingClientRect();
      if (r.right > vw + 2) {
        overflowEls.push(`${el.tagName.toLowerCase()}.${el.className || ""}(right=${Math.round(r.right)}>${vw})`);
      }
    });
    if (overflowEls.length) {
      issues.push(`ELEMENT_CLIPPED_RIGHT(${overflowEls.length}): ${overflowEls.slice(0, 5).join(", ")}`);
    }

    // Mobile touch-target & font-size audit
    if (isMobile) {
      const smallTargets = [];
      document.querySelectorAll("button, input:not([type=checkbox]):not([type=hidden]), select, textarea").forEach((el) => {
        if (!visible(el)) return;
        const r = el.getBoundingClientRect();
        if (r.height < 42 || r.width < 42) {
          smallTargets.push(`${el.tagName.toLowerCase()}#${el.id || el.className}(${Math.round(r.width)}x${Math.round(r.height)})`);
        }
      });
      if (smallTargets.length) {
        issues.push(`SMALL_TOUCH_TARGET(${smallTargets.length}): ${smallTargets.slice(0, 6).join(", ")}`);
      }

      const smallInputs = [];
      document.querySelectorAll("input:not([type=checkbox]):not([type=hidden]), select, textarea").forEach((el) => {
        if (!visible(el)) return;
        const fs = parseFloat(window.getComputedStyle(el).fontSize);
        if (fs < 16) {
          smallInputs.push(`${el.tagName.toLowerCase()}#${el.id || el.className}(fontSize=${fs}px)`);
        }
      });
      if (smallInputs.length) {
        issues.push(`INPUT_FONT_LT_16PX(${smallInputs.length}): ${smallInputs.slice(0, 5).join(", ")}`);
      }
    }

    // Check bottom-nav occlusion of content on mobile
    const nav = document.querySelector("#appNav");
    if (isMobile && nav && visible(nav)) {
      const navBtns = [...nav.querySelectorAll(".nav-btn")].filter(visible);
      const navOverflow = navBtns.filter((b) => b.scrollWidth > b.clientWidth + 2);
      if (navOverflow.length) {
        issues.push(`NAV_LABEL_TRUNCATED(${navOverflow.length}): ${navOverflow.map((b) => b.textContent.trim()).join(", ")}`);
      }
    }

    return { vw, sw, issues };
  }, vp.isMobile);

  if (vp.name !== "mobile-sm") {
    await page.screenshot({ path: path.join(OUT_DIR, `${vp.name}-${label}.png`), fullPage: false });
  }
  return { viewport: vp.name, screen: label, ...metrics };
}

async function loginAs(page, email) {
  // Clear cookies/logout by going fresh
  await page.context().clearCookies();
  await page.goto(BASE_URL, { waitUntil: "domcontentloaded" });
  await page.waitForSelector("#loginEmail", { timeout: 10000 });
  await page.fill("#loginEmail", email);
  await page.fill("#loginPassword", "Campus@123");
  await page.click('#loginForm button[type="submit"]');
  await page.waitForSelector("#appSection:not(.hidden)", { timeout: 10000 });
  await page.waitForTimeout(400);
}

const browser = await chromium.launch();
const allResults = [];
const consoleErrors = [];

for (const vp of VIEWPORTS) {
  const context = await browser.newContext({
    viewport: { width: vp.width, height: vp.height },
    isMobile: vp.isMobile,
    hasTouch: vp.hasTouch,
  });
  const page = await context.newPage();
  page.on("pageerror", (err) => consoleErrors.push(`[${vp.name}] PAGEERROR: ${err.message}`));
  page.on("console", (msg) => {
    if (msg.type() === "error") consoleErrors.push(`[${vp.name}] CONSOLE: ${msg.text()}`);
  });

  // 1. Login
  await page.goto(BASE_URL, { waitUntil: "domcontentloaded" });
  await page.waitForSelector("#loginEmail", { timeout: 10000 });
  allResults.push(await auditPage(page, vp, "01-login"));

  // 2. Student: Grouped Lab Seats -> Seat Picker Sheet -> Empty Rooms -> Bookings
  await loginAs(page, "student@vnrvjiet.in");
  await page.waitForSelector("[data-open-lab]", { timeout: 8000 });
  allResults.push(await auditPage(page, vp, "02-student-labs"));

  await page.click("[data-open-lab]");
  await page.waitForSelector("#seatGrid .seat-btn", { timeout: 5000 });
  allResults.push(await auditPage(page, vp, "03-student-seat-sheet"));
  await page.click("#closeBookingPanel");

  await page.click("#navEmpty");
  await page.waitForSelector("#emptyRoomsList .resource-row", { timeout: 5000 });
  allResults.push(await auditPage(page, vp, "04-student-empty-rooms"));

  await page.click("#navBookings");
  await page.waitForTimeout(400);
  allResults.push(await auditPage(page, vp, "05-student-bookings"));

  // 3. Faculty: Explore Rooms -> Reserve Sheet
  await loginAs(page, "faculty@vnrvjiet.in");
  await page.waitForSelector("[data-open-res]", { timeout: 8000 });
  allResults.push(await auditPage(page, vp, "06-faculty-explore"));

  await page.click("[data-open-res]");
  await page.waitForSelector("#bookingPanel:not(.hidden)", { timeout: 5000 });
  allResults.push(await auditPage(page, vp, "07-faculty-reserve-sheet"));
  await page.click("#closeBookingPanel");

  // 4. Security: Dedicated Security Desk
  await loginAs(page, "security@vnrvjiet.in");
  await page.waitForSelector("#securityRoomsList .data-row", { timeout: 8000 });
  allResults.push(await auditPage(page, vp, "08-security-desk"));

  // 5. Admin: Users + Rooms & Labs
  await loginAs(page, "admin@vnrvjiet.in");
  await page.click("#navAdmin");
  await page.waitForSelector("#adminUsersList .data-row", { timeout: 8000 });
  allResults.push(await auditPage(page, vp, "09-admin-users"));

  await page.click('[data-admin-tab="rooms"]');
  await page.waitForSelector("#adminRoomsList .data-row", { timeout: 8000 });
  allResults.push(await auditPage(page, vp, "10-admin-rooms"));

  await context.close();
}

await browser.close();

let totalIssues = 0;
for (const r of allResults) {
  if (r.issues.length) {
    totalIssues += r.issues.length;
    console.log(`ISSUE [${r.viewport}] ${r.screen}:`);
    for (const i of r.issues) console.log(`  - ${i}`);
  }
}
if (consoleErrors.length) {
  console.log("CONSOLE/PAGE ERRORS:");
  for (const e of consoleErrors) console.log(`  - ${e}`);
}
console.log(`\nAudit complete: ${allResults.length} views checked, ${totalIssues} layout/touch findings, ${consoleErrors.length} console errors.`);
