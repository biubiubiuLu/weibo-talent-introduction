const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const staticDir = path.join(__dirname, "../../main/resources/static");
const stylesCss = fs.readFileSync(path.join(staticDir, "styles.css"), "utf8");
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");
const contactDetailsJs = fs.readFileSync(path.join(staticDir, "contact-details.js"), "utf8");
const mailboxChatJs = fs.readFileSync(path.join(staticDir, "mailbox-chat.js"), "utf8");

test("styles.css hides restricted controls and non-allowed tabs for restricted admin", () => {
    assert.match(stylesCss, /body\[data-restricted-admin="true"\] \.nav-tabs \.nav-tab\[data-view\]:not\(\[data-view="contacts"\]\):not\(\[data-view="mailbox"\]\):not\(\[data-view="meeting-calendar"\]\)/);
    for (const selector of [
        "#taskActiveGlobalBtn",
        "#view-contacts .fp-export-bar",
        "#discoverBtnGroup",
        "#backfillOperatorStatusBtn",
        "#bulkOutreachBtn",
        "#bulkAutoReplyBtn",
        "#mailboxGroupPushBtn",
        "#manualMailOption",
        "#sendManualMailBtn",
        ".mail-chat .mc-initial-new-btn",
        '.mail-chat [data-action="mc-template-follow"]'
    ]) {
        assert.ok(stylesCss.includes(`body[data-restricted-admin="true"] ${selector}`), `Missing CSS hide rule for ${selector}`);
    }
});

test("app.js defines restricted admin mode for fyl with 3 allowed views", () => {
    assert.ok(appJs.includes('const RESTRICTED_ADMIN_USERNAME = "fyl"'));
    assert.ok(appJs.includes('const RESTRICTED_ADMIN_VIEWS = new Set(["contacts", "mailbox", "meeting-calendar"])'));
    assert.ok(appJs.includes("window.isRestrictedAdminMode = isRestrictedAdminMode"));
    assert.ok(appJs.includes("if (typeof isRestrictedAdminMode === \"function\" && isRestrictedAdminMode() && !RESTRICTED_ADMIN_VIEWS.has(view)) return;"));
});

test("contact-details.js skips export bar creation for restricted admin", () => {
    assert.ok(contactDetailsJs.includes("window.isRestrictedAdminMode()"));
});

test("mailbox-chat.js shows updatedByUsername and restricts sending to ready meeting invites for fyl", () => {
    assert.ok(mailboxChatJs.includes("item.updatedByUsername"));
    assert.ok(mailboxChatJs.includes("rec.detail.updatedByUsername"));
    assert.ok(mailboxChatJs.includes("function canCurrentDraftSendForRestrictedAdmin"));
    assert.ok(!mailboxChatJs.includes("currentDraft()"), "must use manualMeetingSnapshot(), not non-existent currentDraft()");
    assert.ok(mailboxChatJs.includes("manualMeetingSnapshot()"));
    assert.ok(mailboxChatJs.includes("发送会议邀请"));
    assert.ok(mailboxChatJs.includes("当前账号仅允许更新草稿或发送会议邀请，不允许普通人工发送"));
    assert.ok(mailboxChatJs.includes("error.status === 401 || (error.status === 403 && !isRestrictedAdmin())"));
});
