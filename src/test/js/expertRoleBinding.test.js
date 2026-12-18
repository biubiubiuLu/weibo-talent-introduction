"use strict";

const { describe, it } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const staticDir = path.join(__dirname, "..", "..", "main", "resources", "static");
const indexHtml = fs.readFileSync(path.join(staticDir, "index.html"), "utf8");
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");
const contactDetailsJs = fs.readFileSync(path.join(staticDir, "contact-details.js"), "utf8");
const mailboxChatJs = fs.readFileSync(path.join(staticDir, "mailbox-chat.js"), "utf8");
const mailboxChatCss = fs.readFileSync(path.join(staticDir, "mailbox-chat.css"), "utf8");
const stylesCss = fs.readFileSync(path.join(staticDir, "styles.css"), "utf8");

describe("expert role binding UI contracts", () => {
    it("index.html wires expertBoundRoleFilter and bumps cache keys consistently", () => {
        assert.match(indexHtml, /id="expertBoundRoleFilter"/);
        assert.match(indexHtml, /<option value="UNASSIGNED">未绑定<\/option>/);
        const keys = [...indexHtml.matchAll(/\?v=([A-Za-z0-9._-]+)/g)].map((m) => m[1]);
        assert.ok(keys.length >= 10);
        assert.equal(new Set(keys).size, 1, "all ?v= cache keys in index.html must match");
        assert.ok(keys[0].length > 0);
    });

    it("contacts and calendar CSS plus mailbox-chat CSS declare role styles", () => {
        assert.match(stylesCss, /\.expert-role-badge\b/);
        assert.match(stylesCss, /\.fp-role-inline\b/);
        assert.match(stylesCss, /\.calendar-role-select\b/);
        assert.match(stylesCss, /\.calendar-chip-role\b/);
        assert.match(mailboxChatCss, /\.mc-badge\.mc-role-badge\b/);
        assert.match(mailboxChatCss, /\.mc-role-select\b/);
    });

    it("contact-details.js mounts admin editable select and fyl readonly badge, and passes boundRole to export", () => {
        assert.match(contactDetailsJs, /const boundRole=document\.getElementById\('expertBoundRoleFilter'\)\?\.value\|\|'';/);
        assert.match(contactDetailsJs, /if\(boundRole\)params\.set\('boundRole',boundRole\);/);
        assert.match(contactDetailsJs, /data-role="fp-role-select"/);
        assert.match(contactDetailsJs, /fp-role-readonly/);
    });

    it("mailbox-chat.js renders role filter, card badge, admin bind selector, and fyl readonly badge", () => {
        assert.match(mailboxChatJs, /select\.setAttribute\("id", "mailboxFilterBoundRole"\)/);
        assert.match(mailboxChatJs, /if \(filters\.boundRole && filters\.boundRole !== "ALL"\) params\.set\("boundRole", filters\.boundRole\);/);
        assert.match(mailboxChatJs, /data-role="mc-role-badge"/);
        assert.match(mailboxChatJs, /data-action="mc-set-bound-role"/);
        assert.match(mailboxChatJs, /data-role="mc-header-role-badge"/);
    });

    it("app.js meetingCalendarFetchEvents forwards boundRole when not ALL", async () => {
        const start = appJs.indexOf("async function meetingCalendarFetchEvents(");
        const end = appJs.indexOf("async function meetingCalendarFetchEvent(", start);
        assert.ok(start > 0 && end > start);
        const fnSrc = appJs.slice(start, end);
        const calls = [];
        const sandbox = {
            MEETING_CALENDAR_MAX_PAGES: 5,
            MEETING_CALENDAR_PAGE_LIMIT: 100,
            URLSearchParams,
            api: async (url) => {
                calls.push(url);
                return { items: [{ id: 1, boundRoleCode: "fyl", boundRoleName: "fyl" }], nextCursor: null };
            }
        };
        vm.runInNewContext(fnSrc, sandbox);
        const rows = await sandbox.meetingCalendarFetchEvents({
            from: "2026-12-01T00:00:00Z",
            to: "2026-12-31T00:00:00Z",
            showCancelled: false,
            boundRole: "fyl"
        });
        assert.equal(rows.length, 1);
        assert.equal(calls.length, 1);
        const q = new URLSearchParams(calls[0].split("?")[1]);
        assert.equal(q.get("boundRole"), "fyl");

        await sandbox.meetingCalendarFetchEvents({
            from: "2026-12-01T00:00:00Z",
            to: "2026-12-31T00:00:00Z",
            showCancelled: false,
            boundRole: "ALL"
        });
        const qAll = new URLSearchParams(calls[1].split("?")[1]);
        assert.equal(qAll.get("boundRole"), null);
    });
});
