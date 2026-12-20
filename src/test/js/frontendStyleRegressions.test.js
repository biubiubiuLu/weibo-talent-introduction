"use strict";

const { describe, it } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const staticDir = path.join(__dirname, "..", "..", "main", "resources", "static");
const stylesCss = fs.readFileSync(path.join(staticDir, "styles.css"), "utf8");
const mailboxChatCss = fs.readFileSync(path.join(staticDir, "mailbox-chat.css"), "utf8");
const contactDetailsCss = fs.readFileSync(path.join(staticDir, "contact-details.css"), "utf8");
const consoleShellCss = fs.readFileSync(path.join(staticDir, "console-shell.css"), "utf8");
const consoleThemeCss = fs.readFileSync(path.join(staticDir, "console-theme.css"), "utf8");
const indexHtml = fs.readFileSync(path.join(staticDir, "index.html"), "utf8");
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");
const materialCoverageJs = fs.readFileSync(path.join(staticDir, "material-coverage.js"), "utf8");

describe("recent frontend style regression guards", () => {
    it("centers coverage-dialog and forces horizontal row layout against global label reset", () => {
        assert.match(stylesCss, /\.coverage-dialog\{[^}]*position:fixed;[^}]*inset:0;[^}]*margin:auto;/);
        assert.match(stylesCss, /\.coverage-dialog :is\(header,label,footer\)\{[^}]*flex-direction:row;/);
        assert.match(stylesCss, /\.coverage-detail aside:empty\{display:none;margin:0\}/);
    });

    it("prevents global select/label rules from stretching role controls across mailbox, contacts, and calendar", () => {
        assert.match(mailboxChatCss, /\.mail-chat \.mc-badge\.mc-role-badge\{[^}]*align-self:flex-start;[^}]*width:max-content;/);
        assert.match(mailboxChatCss, /\.mail-chat \.mc-role-select\{[^}]*width:auto;[^}]*min-height:29px;/);
        assert.match(stylesCss, /\.fp-role-inline\{[^}]*flex-direction:row;[^}]*height:24px;/);
        assert.match(stylesCss, /\.fp-role-inline \.fp-role-select\{[^}]*width:auto;[^}]*height:auto;[^}]*min-height:0;/);
        assert.match(stylesCss, /#view-meeting-calendar \.calendar-role-select\{[^}]*width:auto;[^}]*min-height:30px;/);
    });

    it("keeps coverage-active, button.small, danger-outline, and mailbox coverage-button effective after console-shell.css", () => {
        assert.match(consoleShellCss, /\.console-ui \.button\.small\{[^}]*min-height:26px;/);
        assert.match(consoleShellCss, /\.console-ui \.button\.coverage-active\{[^}]*background:#e3efff;/);
        assert.match(consoleShellCss, /\.console-ui \.button\.danger-outline\{[^}]*color:#c53030;/);
        assert.match(consoleShellCss, /\.mc-search-row \.coverage-button\{[^}]*height:34px;[^}]*text-overflow:ellipsis/);
    });

    it("keeps expert filter primary row aligned for 10 filters and groups expert-row-actions", () => {
        assert.match(stylesCss, /\.expert-filter-row-primary\s*\{\s*grid-template-columns:\s*repeat\(5, minmax\(0, 1fr\)\);/);
        assert.match(appJs, /<div class="expert-row-actions">[\s\S]*?expert-archive-row-btn[\s\S]*?<\/div>/);
        assert.match(materialCoverageJs, /data-empty="/);
        assert.match(stylesCss, /\.mail-chat \.mc-person-meta \.coverage-pill\[data-empty="true"\]\{display:none\}/);
    });

    it("preserves manual material label inside fp-material-menu and fixes mailbox heading/tabs/popover", () => {
        assert.match(contactDetailsCss, /#view-contacts \.is-list-collapsed #contactHeadMoreRow \.contact-head-label\{display:none\}/);
        assert.doesNotMatch(contactDetailsCss, /#view-contacts \.is-list-collapsed \.contact-head-status-row \.contact-head-label\{display:none\}/);
        assert.match(consoleShellCss, /\.console-ui \.mc-person-heading\{display:flex;align-items:center;/);
        assert.match(consoleShellCss, /\.mc-filter:not\(\.mailbox-tab-primary\):not\(\.mailbox-tab-more-item\)/);
        assert.match(consoleShellCss, /\.mc-filter-fields:has\(#mailboxFilterBoundRole\) \.mc-field:has\(#mailboxFilterRecipient\)\{grid-column:1 \/ -1\}/);
    });

    it("styles archive dialogs/detail view and adapts recent components in console-theme.css dark mode", () => {
        assert.match(indexHtml, /<button class="button cr-iconbtn" aria-label="关闭归档列表">×<\/button>/);
        assert.match(stylesCss, /#expertArchiveConfirmDialog \.cr-dialogbody \[role="alert"\]/);
        assert.match(stylesCss, /#expertArchiveListRows \.archive-list-pager/);
        assert.match(stylesCss, /\.archived-contact-banner\{/);
        assert.match(consoleThemeCss, /\.coverage-dialog/);
        assert.match(consoleThemeCss, /\.button\.coverage-active:not\(:disabled\)/);
        assert.match(consoleThemeCss, /\.fp-role-inline \.fp-role-select \{ background:transparent;/);
        assert.match(consoleThemeCss, /\.mail-chat \.mc-role-select:not\(\.is-unbound\)/);
        assert.match(consoleThemeCss, /#view-meeting-calendar :is\(\.calendar-agenda-card,\.calendar-list-card\)/);
        assert.match(consoleThemeCss, /\.mc-filter\[data-chip=suspended\]\[aria-pressed=true\]/);
    });
});
