const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const STATIC_DIR = path.resolve(__dirname, "../../main/resources/static");
const MAILBOX_CHAT_SRC = fs.readFileSync(path.join(STATIC_DIR, "mailbox-chat.js"), "utf8");

function loadMailboxChatModule() {
    const sandbox = {
        window: {},
        console,
        setTimeout,
        clearTimeout,
        Promise,
        Map,
        Set,
        WeakMap,
        URLSearchParams
    };
    sandbox.window = sandbox;
    sandbox.globalThis = sandbox;
    vm.runInNewContext(MAILBOX_CHAT_SRC, sandbox, { filename: "mailbox-chat.js" });
    return sandbox.MailboxChat;
}

test("normalizeClearedPlainText strips NBSP, zero-width chars, trailing spaces, and double blank lines", () => {
    const MailboxChat = loadMailboxChatModule();
    const pasted = [
        "",
        "Dear Dr.\u00a0Molontay,   ",
        "",
        "\u00a0",
        "",
        "Thank you for joining our meeting.\u200b",
        "\u00a0\t ",
        "1. PhD degree certificate",
        "2. Copy of passport bio page  ",
        "",
        "",
        "Best regards,",
        "WuWei",
        "Qingfei Tech Talent Team",
        "   "
    ].join("\r\n");

    const cleaned = MailboxChat.normalizeClearedPlainText(pasted);
    assert.equal(cleaned, [
        "Dear Dr. Molontay,",
        "",
        "Thank you for joining our meeting.",
        "",
        "1. PhD degree certificate",
        "2. Copy of passport bio page",
        "",
        "Best regards,",
        "WuWei",
        "Qingfei Tech Talent Team"
    ].join("\n"));
});

test("plainTextToCleanManualHtml renders clean escaped paragraphs and returns empty string for blank input", () => {
    const MailboxChat = loadMailboxChatModule();
    assert.equal(MailboxChat.plainTextToCleanManualHtml(" \u00a0\n\n "), "");
    const html = MailboxChat.plainTextToCleanManualHtml(
        "Dear Dr.\u00a0Molontay,\n\n\u00a0\n\nA < B & C\nLine 2\n\nBest regards,\nWuWei"
    );
    assert.equal(
        html,
        "<div>Dear Dr. Molontay,<br><br>A &lt; B &amp; C<br>Line 2<br><br>Best regards,<br>WuWei</div>"
    );
});

test("mailbox-chat.js places 清除格式 button in status row beside 放弃草稿 and wires action & disabled states", () => {
    const statusRowMatch = MAILBOX_CHAT_SRC.match(
        /<div class="mailbox-draft-status-row">[\s\S]*?<\/div>/
    );
    assert.ok(statusRowMatch, "mailbox-draft-status-row should exist");
    const statusRowHtml = statusRowMatch[0];
    const clearIdx = statusRowHtml.indexOf('data-action="mc-clear-format">清除格式</button>');
    const discardIdx = statusRowHtml.indexOf('data-action="mc-discard-draft">放弃草稿</button>');
    assert.ok(clearIdx > -1, "清除格式 button should be in mailbox-draft-status-row");
    assert.ok(discardIdx > clearIdx, "清除格式 button should appear beside 放弃草稿");

    assert.match(MAILBOX_CHAT_SRC, /if \(action === "mc-clear-format"\)\s*\{\s*clearManualEditorFormat\(\);\s*return;\s*\}/);
    assert.match(MAILBOX_CHAT_SRC, /function clearManualEditorFormat\(\)/);
    assert.match(MAILBOX_CHAT_SRC, /querySelector\('\.mailbox-draft-status-row \[data-action="mc-clear-format"\]'\)/);
});
