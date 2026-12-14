// Injected on user action. Highlighting reads visible titles; Capture may expand details.
(function () {
  'use strict';
  const api = globalThis.ContactOutExport;
  const selector = 'input[type="checkbox"], [role="checkbox"]';
  const ignored = 'script,style,noscript,template,textarea,input,select,[hidden],[aria-hidden="true"],[data-contactout-review-badge]';
  function rendered(element) {
    if (!element || element.closest(ignored)) return false;
    for (let current = element; current; current = current.parentElement) {
      if (current.tagName === 'DETAILS' && !current.open) {
        const summary = [...current.children].find(child => child.tagName === 'SUMMARY');
        if (!summary?.contains(element)) return false;
      }
      const style = getComputedStyle(current);
      if (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse' || Number(style.opacity) === 0) return false;
    }
    return !!element.getClientRects().length;
  }
  function visibleText(element) {
    const parts = [];
    const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const node = walker.currentNode;
      if (!node.textContent.trim() || !rendered(node.parentElement)) continue;
      // Excludes unrendered nodes, including closed details and hidden descendants.
      const range = document.createRange();
      range.selectNodeContents(node);
      if (range.getClientRects().length) parts.push(node.textContent.trim());
    }
    return parts.join('\n');
  }
  function linksIn(element) {
    return [...element.querySelectorAll('a[href]')].filter(rendered).filter(anchor => {
      try {
        const url = new URL(anchor.href, location.href);
        return /(^|\.)linkedin\.com$/i.test(url.hostname) && /^\/in\/[^/]+/.test(url.pathname);
      } catch { return false; }
    });
  }
  function checkboxCount(element) {
    // Some components contain both role=checkbox and a nested native checkbox.
    return [...element.querySelectorAll(selector)].filter(box => !box.parentElement.closest(selector)).length;
  }
  function isCardText(text) {
    const lines = text.split('\n').filter(Boolean);
    return lines.length >= 3 && lines.some(line => !/@/.test(line) && /[a-z\u3400-\u9fff]{2}/i.test(line));
  }
  function findCard(seed, requireEmail = true) {
    for (let node = seed.parentElement; node && node !== document.body; node = node.parentElement) {
      const count = checkboxCount(node);
      if (count > 1) return null; // Never combine multiple people into one row.
      const text = visibleText(node);
      if ((requireEmail && !api.emailsFromText(text).length) || !isCardText(text)) continue;
      if (count === 1 && (linksIn(node).length === 1 || /\bat\b[\s\S]{0,240}\b(?:19|20)\d{2}/i.test(text))) return node;
      if ((node.matches('article,li,[role="listitem"]') || /(?:profile|person|contact)[-_]?card/i.test(node.className || '')) && linksIn(node).length === 1) return node;
    }
    return null;
  }
  function parseCard(card, index) {
    const profileText = visibleText(card);
    const emails = api.emailsFromText(profileText);
    const anchors = linksIn(card);
    const linkedNames = anchors.map(anchor => visibleText(anchor)).filter(text => text && !/^(in|linkedin|profile|view.*)$/i.test(text) && text.length < 100);
    const fields = api.parseProfileText(profileText, linkedNames[0]);
    const linkedin = anchors.length ? (() => { const url = new URL(anchors[0].href); return url.origin + url.pathname.replace(/\/$/, ''); })() : '';
    const now = new Date().toISOString();
    return { ...fields, linkedin, emails, source: 'ContactOut', sourceUrl: location.origin + location.pathname, firstCapturedAt: now, capturedAt: now, needsReview: true, profileText, cardIndex: index + 1 };
  }
  function findVisibleCards() {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const seeds = [];
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const node = walker.currentNode;
      if (api.emailsFromText(node.textContent).length && rendered(node.parentElement)) seeds.push(node);
    }
    const cards = new Set();
    let unmatched = 0;
    for (const seed of seeds) {
      const card = findCard(seed);
      if (card) cards.add(card); else unmatched++;
    }
    return { cards: [...cards], unmatched };
  }
  function moreButton(card) {
    return [...card.querySelectorAll('button, [role="button"]')].find(button =>
      rendered(button) && !button.disabled && button.getAttribute('aria-disabled') !== 'true' &&
      /^(?:[.\u2026\s]*more|show\s+more)[\s\u2304\u25be\u25bc]*$/i.test(visibleText(button).trim()));
  }
  globalThis.collectContactOutVisible = function () {
    const { cards, unmatched } = findVisibleCards();
    const rows = cards.map(parseCard).filter(row => row.emails.length);
    return { rows, unmatched, scannedAt: new Date().toISOString() };
  };
  globalThis.expandAndCollectContactOutVisible = async function () {
    const targets = findVisibleCards().cards.map(card => ({
      emails: api.emailsFromText(visibleText(card)),
      linkedin: linksIn(card)[0]?.href || ''
    }));
    let expanded = 0;
    let expansionFailed = 0;
    const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
    for (const target of targets) {
      // Re-resolve after each click: React may replace the original card nodes.
      const resolveCard = () => findVisibleCards().cards.find(card => target.linkedin
        ? linksIn(card).some(link => link.href === target.linkedin)
        : api.emailsFromText(visibleText(card)).some(email => target.emails.includes(email)));
      const card = resolveCard();
      if (!card) { expansionFailed++; continue; }
      const button = moreButton(card);
      if (!button) continue; // Already expanded, or no supported detail control.
      const before = visibleText(card);
      try {
        button.click();
        let complete = false;
        let previousText = before;
        let stableSince = Date.now();
        const deadline = Date.now() + 2000;
        while (Date.now() < deadline) {
          await pause(100);
          const current = resolveCard();
          if (!current) continue;
          const text = visibleText(current);
          if (text !== previousText) { previousText = text; stableSince = Date.now(); }
          if (!moreButton(current) && text !== before && Date.now() - stableSince >= 300) {
            complete = true;
            break;
          }
        }
        if (complete) expanded++; else expansionFailed++;
      } catch { expansionFailed++; }
    }
    return { ...globalThis.collectContactOutVisible(), expanded, expansionFailed };
  };
  function profileCardsForReview() {
    const cards = new Set();
    for (const seed of document.querySelectorAll(selector + ',a[href*="linkedin.com/in/"]')) {
      // Native checkboxes may be visually hidden inside a rendered custom control.
      if (!rendered(seed) && !rendered(seed.parentElement)) continue;
      const card = findCard(seed, false);
      if (card) cards.add(card);
    }
    return [...cards].filter(card => ![...cards].some(other => other !== card && card.contains(other)));
  }
  // Analysis may expand visible employment history, but never email/phone or any other card control.
  globalThis.expandContactOutReviewDetails = async function () {
    const targets = profileCardsForReview().map(card => {
      const link = linksIn(card)[0];
      const text = visibleText(card);
      return { linkedin: link?.href || '', name: link ? visibleText(link) : '', fingerprint: text.slice(0, 240) };
    });
    let expanded = 0;
    let expansionFailed = 0;
    const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
    for (const target of targets) {
      const resolveCard = () => profileCardsForReview().find(card => {
        if (target.linkedin) return linksIn(card).some(link => link.href === target.linkedin);
        const text = visibleText(card);
        return target.name ? text.includes(target.name) : text.includes(target.fingerprint);
      });
      const card = resolveCard();
      if (!card) { expansionFailed++; continue; }
      const button = moreButton(card);
      if (!button) continue; // Already expanded, or no supported detail control.
      const before = visibleText(card);
      try {
        button.click();
        let complete = false;
        let previousText = before;
        let stableSince = Date.now();
        const deadline = Date.now() + 2000;
        while (Date.now() < deadline) {
          await pause(100);
          const current = resolveCard();
          if (!current) continue;
          const text = visibleText(current);
          if (text !== previousText) { previousText = text; stableSince = Date.now(); }
          if (!moreButton(current) && text !== before && Date.now() - stableSince >= 300) {
            complete = true;
            break;
          }
        }
        if (complete) expanded++; else expansionFailed++;
      } catch { expansionFailed++; }
      await pause(80);
    }
    return { scanned: targets.length, expanded, expansionFailed };
  };
  globalThis.readContactOutCompanyFilters = function () {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const names = new Set();
    // A company filter label, never names inferred from expert result cards.
    const labels = [...document.querySelectorAll('label,legend,h3,h4,div,span,p')]
      .filter(node => rendered(node) && /^(Company|Companies|企业|公司)$/i.test(node.textContent.trim()) &&
        ![...node.children].some(child => /^(Company|Companies|企业|公司)$/i.test(child.textContent.trim())));
    for (const label of labels) {
      let group = label.parentElement;
      for (let depth = 0; group && depth < 3; depth++, group = group.parentElement) {
        const otherField = [...group.querySelectorAll('label,legend,h3,h4,div,span,p')].some(node => node !== label && /^(Job title|Name|Seniority|Location|Skills|Job Function|岗位|姓名|地点)$/i.test(node.textContent.trim()));
        if (otherField) break;
        if (group.querySelector('a[href*="linkedin.com/in/"],h3:not(:first-child)') || group.querySelectorAll(selector).length > 1) break;
        const tokens = [...group.querySelectorAll('[class*="multiValue"],[class*="MultiValue"],[class*="chip"],[class*="Chip"],[data-value],[aria-selected="true"]')]
          .filter(rendered).filter(node => !node.closest('[role="listbox"]'));
        const textTokens = tokens.filter(node => !tokens.some(other => other !== node && other.contains(node)));
        for (const token of textTokens) {
          const clone = token.cloneNode(true);
          clone.querySelectorAll('button,[role="button"],svg,[aria-label*="remove" i]').forEach(n => n.remove());
          const name = clone.textContent.replace(/\s*[×✕]\s*$/, '').replace(/\s+/g, ' ').trim();
          if (name.length >= 2 && name.length <= 200 && !/@|select company|current or past/i.test(name)) names.add(name);
        }
        if (names.size) break;
      }
    }
    return { companies: [...names], url: location.href };
  };
  globalThis.markContactOutForCompanySnapshot = function (snapshot, roles, enterprises) {
    const current = globalThis.readContactOutCompanyFilters();
    if (current.url !== snapshot.url || JSON.stringify(current.companies) !== JSON.stringify(snapshot.companies)) return { stale: true };
    return globalThis.markContactOutIgnored(roles, enterprises);
  };
  function visibleJobs(card) {
    const candidates = [card, ...card.querySelectorAll('div,p,li,span')]
      .filter(rendered).map(node => ({ node, job: api.parseEmploymentText(visibleText(node)) }))
      .filter(item => item.job);
    // Keep the smallest complete employment blocks. Never search skills or biographies.
    return candidates.filter(item => !candidates.some(other => other !== item && item.node.contains(other.node)))
      .map(item => item.job);
  }
  function hasUnparsedEmployment(card) {
    const candidates = [card, ...card.querySelectorAll('div,p,li,span')].filter(rendered)
      .map(node => ({ node, text: visibleText(node).replace(/\s+/g, ' ').trim() }))
      .filter(({ text }) => !/^skills?\s*:/i.test(text) && (/\bat\b/i.test(text) ||
        (/\b(engineer|scientist|chemist|research|manager|director|operator|intern|trainee|technician|fellow|officer|developer|recruiter|assistant|technologist|head)\b|工程|研发|研究|经理|总监|实习|技术/i.test(text) &&
        /\bPresent\b|[-–—]\s*(?:19|20)\d{2}\b/i.test(text))));
    return candidates.filter(item => !candidates.some(other => other !== item && item.node.contains(other.node)))
      .some(item => !api.parseEmploymentText(item.text));
  }
  function clearReviewMarks() {
    for (const badge of document.querySelectorAll('[data-contactout-review-badge]')) badge.remove();
    for (const card of document.querySelectorAll('[data-contactout-ignore]')) card.removeAttribute('data-contactout-ignore');
    for (const card of document.querySelectorAll('[data-contactout-review]')) card.removeAttribute('data-contactout-review');
  }
  function clearCardReviewMark(card) {
    for (const badge of card.querySelectorAll('[data-contactout-review-badge]')) badge.remove();
    card.removeAttribute('data-contactout-ignore');
    card.removeAttribute('data-contactout-review');
  }
  function ensureReviewStyle() {
    let style = document.getElementById('contactout-review-style');
    if (!style) {
      style = document.createElement('style');
      style.id = 'contactout-review-style';
      document.head.append(style);
    }
    style.textContent = '[data-contactout-ignore="yes"]{outline:2px solid #dc2626!important;outline-offset:-2px!important}' +
      '[data-contactout-review="review"]{outline:2px solid #d97706!important;outline-offset:-2px!important}';
  }
  globalThis.contactOutReviewSignature = function () {
    return profileCardsForReview().map(card => {
      const linkedin = linksIn(card)[0]?.href || '';
      return linkedin + '\u0001' + visibleText(card);
    }).join('\u0002');
  };
  globalThis.clearContactOutIgnoreMarks = function () {
    const state = globalThis.__contactoutReviewState;
    if (state?.observer) state.observer.disconnect();
    if (state?.timer) clearTimeout(state.timer);
    globalThis.__contactoutReviewState = null;
    clearReviewMarks();
    document.getElementById('contactout-review-style')?.remove();
    return { cleared: true };
  };
  globalThis.markContactOutIgnored = function (input = api.defaultIgnoreConfig(), enterpriseInput, options = {}) {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const mode = options?.mode === 'phd-rnd' ? 'phd-rnd' : 'enterprise';
    const config = api.validateIgnoreConfig(input);
    const enterpriseConfig = enterpriseInput === undefined ? undefined : api.validateEnterpriseConfig(enterpriseInput);
    const previousState = globalThis.__contactoutReviewState;
    if (previousState?.observer) previousState.observer.disconnect();
    if (previousState?.timer) clearTimeout(previousState.timer);
    ensureReviewStyle();
    const cards = profileCardsForReview();
    const visibleCards = new Set(cards);
    for (const card of document.querySelectorAll('[data-contactout-ignore],[data-contactout-review]')) {
      if (!visibleCards.has(card)) clearCardReviewMark(card);
    }
    let marked = 0;
    let unknown = 0;
    let kept = 0;
    for (const card of cards) {
      const cardText = visibleText(card);
      const jobs = visibleJobs(card);
      const current = jobs.filter(job => job.current);
      const visiblePresentCount = (cardText.match(/\bPresent\b/gi) || []).length;
      const incomplete = !current.length || current.length < visiblePresentCount ||
        (config.schemaVersion >= 2 && (Boolean(moreButton(card)) || hasUnparsedEmployment(card)));
      const result = mode === 'phd-rnd'
        ? api.classifyPhdRndProfile(cardText, jobs, { incomplete })
        : api.classifyProfileJobs(jobs, config, { incomplete, ...(enterpriseConfig ? { enterpriseConfig } : {}) });
      if (result.status === 'keep') {
        kept++;
        clearCardReviewMark(card);
        continue;
      }
      if (result.status === 'review') unknown++; else marked++;
      if (mode !== 'phd-rnd' && result.status === 'review' && config.schemaVersion === 1) {
        clearCardReviewMark(card);
        continue;
      }
      const attribute = result.status === 'review' ? 'data-contactout-review' : 'data-contactout-ignore';
      const value = result.status === 'review' ? 'review' : 'yes';
      const opposite = attribute === 'data-contactout-review' ? 'data-contactout-ignore' : 'data-contactout-review';
      if (card.getAttribute(attribute) === value && !card.hasAttribute(opposite)) {
        for (const badge of card.querySelectorAll(':scope > [data-contactout-review-badge]')) badge.remove();
        continue;
      }
      clearCardReviewMark(card);
      card.setAttribute(attribute, value);
    }
    globalThis.__contactoutReviewState = {};
    return { scanned: cards.length, marked, unknown, kept };
  };

  function isControlDisabled(el) {
    if (!el) return true;
    if (el.disabled === true || el.getAttribute('aria-disabled') === 'true' || el.hasAttribute('disabled')) return true;
    const classes = el.classList ? [...el.classList] : String(el.className || '').split(/\s+/).filter(Boolean);
    if (classes.some(cls => cls === 'disabled' || cls === 'cursor-not-allowed' || cls === 'pointer-events-none')) return true;
    const style = getComputedStyle(el);
    return style.pointerEvents === 'none' || style.cursor === 'not-allowed';
  }
  function viewEmailButtonIn(root) {
    if (!root) return null;
    const isMatch = el => /^view\s+emails?$/i.test(visibleText(el).replace(/\s+/g, ' ').trim());
    const primary = [...root.querySelectorAll('button, [role="button"], a')].find(el =>
      rendered(el) && !isControlDisabled(el) && isMatch(el));
    if (primary) return primary;
    return [...root.querySelectorAll('div, span')].find(el =>
      rendered(el) && el.children.length <= 2 && !isControlDisabled(el) &&
      isMatch(el) && getComputedStyle(el).cursor === 'pointer') || null;
  }
  function rowContainerFor(card) {
    if (!card) return null;
    if (viewEmailButtonIn(card) || api.emailsFromText(visibleText(card)).length) return card;
    let best = card;
    for (let parent = card.parentElement; parent && parent !== document.body; parent = parent.parentElement) {
      if (checkboxCount(parent) > 1 || linksIn(parent).length > 1) break;
      best = parent;
      if (viewEmailButtonIn(best) || api.emailsFromText(visibleText(best)).length) return best;
    }
    return best;
  }
  function viewEmailButton(card) {
    return viewEmailButtonIn(rowContainerFor(card));
  }
  function cardMatchesRevealScope(card, scope) {
    if (scope === 'none') return false;
    if (scope === 'all') return true;
    if (scope === 'keep') return !card.hasAttribute('data-contactout-ignore') && !card.hasAttribute('data-contactout-review');
    return !card.hasAttribute('data-contactout-ignore');
  }
  function detectContactOutBlocker() {
    if (/\/(?:login|signin|sign-in)\b/i.test(location.pathname)) {
      return { code: 'login', reason: '检测到跳转登录页，已自动暂停，请重新登录后再继续。' };
    }
    const challengeFrame = [...document.querySelectorAll('iframe[src]')].find(frame =>
      rendered(frame) && /captcha|turnstile|challenge|hcaptcha|recaptcha/i.test(frame.getAttribute('src') || ''));
    if (challengeFrame) {
      return { code: 'challenge', reason: '检测到人机验证，已自动暂停，请人工处理后再继续。' };
    }
    const overlays = [...document.querySelectorAll('[role="dialog"], [aria-modal="true"], [role="alert"], [class*="modal" i], [class*="Modal" i], [class*="toast" i], [class*="Toast" i]')]
      .filter(rendered);
    for (const overlay of overlays) {
      const text = visibleText(overlay);
      if (/verify you are human|complete the captcha|security check|too many requests|rate limit/i.test(text)) {
        return { code: 'challenge', reason: '检测到人机验证或限流提示，已自动暂停，请人工处理后再继续。' };
      }
      if (/out of credits|no credits|credit limit|used all[\s\S]{0,40}credits|insufficient credits|daily limit|upgrade[\s\S]{0,40}(?:plan|credits|continue)/i.test(text)) {
        return { code: 'quota', reason: '检测到邮箱额度不足或升级提示，已自动暂停。' };
      }
    }
    const bodyText = visibleText(document.body);
    if (/verify you are human|complete the captcha|too many requests/i.test(bodyText)) {
      return { code: 'challenge', reason: '检测到人机验证或限流提示，已自动暂停，请人工处理后再继续。' };
    }
    return null;
  }
  const PROFILE_RANGE_RE = /\b[\d,]+\s*[-–—]\s*[\d,]+\s+of\s+[\d,.]+\s*[kmb]?\+?\s+profiles?\b/i;
  function findPaginationInfo() {
    const matches = [...document.querySelectorAll('div, span, p, nav')]
      .filter(rendered)
      .filter(el => PROFILE_RANGE_RE.test(visibleText(el)));
    const profileNode = matches.find(el => !matches.some(other => other !== el && el.contains(other))) || null;
    const pageText = profileNode ? (visibleText(profileNode).match(PROFILE_RANGE_RE)?.[0] || '') : '';
    let container = profileNode ? profileNode.parentElement : null;
    for (let depth = 0; depth < 6 && container; depth++, container = container.parentElement) {
      if (container.querySelector('a[href*="linkedin.com/in/"]')) { container = null; break; }
      const controls = [...container.querySelectorAll('button, a, [role="button"], [tabindex], [class*="cursor-pointer"]')].filter(rendered);
      if (controls.length >= 2) break;
    }
    if (!container) {
      container = [...document.querySelectorAll('nav[aria-label*="pagination" i], [role="navigation"][aria-label*="pagination" i], [class*="pagination" i]')]
        .filter(rendered)
        .find(el => !el.querySelector('a[href*="linkedin.com/in/"]')) || null;
    }
    return { container, profileNode, pageText };
  }
  function findNextPageControl() {
    const { container, profileNode, pageText } = findPaginationInfo();
    const searchRoot = container || document;
    const isCardControl = el => Boolean(el.closest('section') && el.closest('section').querySelector('a[href*="linkedin.com/in/"]'));
    const baseCandidates = [...searchRoot.querySelectorAll('button, a, [role="button"]')].filter(rendered).filter(el => !isCardControl(el));
    const explicit = baseCandidates.find(el => {
      const label = [el.getAttribute('aria-label'), el.getAttribute('title'), el.getAttribute('data-testid'), el.getAttribute('rel')].filter(Boolean).join(' ');
      const text = visibleText(el).trim();
      return /\bnext\b|next[-_ ]?page/i.test(label) || /^(?:next|下一页|>|›|»)$/i.test(text);
    });
    if (explicit) return { control: explicit, disabled: isControlDisabled(explicit), pageText };
    if (container) {
      const extraClickables = [...container.querySelectorAll('[tabindex], [class*="cursor-pointer"], div, span')]
        .filter(rendered)
        .filter(el => !isCardControl(el) && el.querySelector('svg') && el.children.length <= 2)
        .filter(el => {
          const r = el.getBoundingClientRect();
          return r.width >= 14 && r.width <= 64 && r.height >= 14 && r.height <= 48 &&
            (el.hasAttribute('tabindex') || /cursor-pointer/i.test(String(el.className || '')) || getComputedStyle(el).cursor === 'pointer');
        });
      const rawPool = [...new Set([...baseCandidates, ...extraClickables])];
      const deduped = rawPool.filter(el => !rawPool.some(other => other !== el && el.contains(other)));
      const profileRect = profileNode ? profileNode.getBoundingClientRect() : null;
      const arrows = deduped.filter(el => {
        if (el.tagName === 'SELECT' || el.getAttribute('aria-haspopup') === 'listbox') return false;
        const text = visibleText(el).trim();
        if (/^[\d,]+$/.test(text) || /^page\s*[\d,]+$/i.test(text)) return false;
        if (profileRect) {
          const r = el.getBoundingClientRect();
          if (Math.abs(r.top - profileRect.top) > 50) return false;
          if (r.left < profileRect.right - 8) return false;
        }
        return true;
      }).sort((a, b) => a.getBoundingClientRect().left - b.getBoundingClientRect().left);
      if (arrows.length >= 2) {
        const last = arrows[arrows.length - 1];
        return { control: last, disabled: isControlDisabled(last), pageText };
      }
    }
    return { control: null, disabled: true, pageText };
  }
  async function interruptiblePause(ms) {
    const end = Date.now() + Math.max(0, ms);
    while (Date.now() < end) {
      if (globalThis.__contactOutBatchStopRequested) return true;
      await new Promise(resolve => setTimeout(resolve, Math.min(150, end - Date.now())));
    }
    return Boolean(globalThis.__contactOutBatchStopRequested);
  }
  globalThis.setContactOutBatchMode = function (active) {
    globalThis.__contactOutBatchCapturing = Boolean(active);
    if (!active) globalThis.__contactOutBatchStopRequested = false;
    return { active: globalThis.__contactOutBatchCapturing };
  };
  globalThis.stopContactOutBatch = function () {
    globalThis.__contactOutBatchStopRequested = true;
    return { stopped: true };
  };
  globalThis.getContactOutPageState = function () {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const blocker = detectContactOutBlocker();
    const { control, disabled, pageText } = findNextPageControl();
    return {
      url: location.href,
      signature: globalThis.contactOutReviewSignature(),
      pageText,
      cardCount: profileCardsForReview().length,
      hasNext: Boolean(control && !disabled),
      nextFound: Boolean(control),
      blockedReason: blocker ? blocker.reason : ''
    };
  };
  globalThis.revealContactOutEmails = async function (options = {}) {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const scope = ['keep', 'not-red', 'all', 'none'].includes(options.scope) ? options.scope : 'not-red';
    const delayMinMs = Math.max(0, Number(options.delayMinMs ?? 900));
    const delayMaxMs = Math.max(delayMinMs, Number(options.delayMaxMs ?? 2000));
    const cardTimeoutMs = Math.max(500, Number(options.cardTimeoutMs ?? 6000));
    if (scope === 'none') {
      return { eligible: 0, clicked: 0, revealed: 0, alreadyVisible: 0, skipped: 0, failed: 0, stopped: false, blockedReason: '' };
    }
    const initialBlocker = detectContactOutBlocker();
    if (initialBlocker) {
      return { eligible: 0, clicked: 0, revealed: 0, alreadyVisible: 0, skipped: 0, failed: 0, stopped: false, blockedReason: initialBlocker.reason };
    }
    const targets = profileCardsForReview().map(card => {
      const link = linksIn(card)[0];
      const text = visibleText(card);
      return { linkedin: link?.href || '', name: link ? visibleText(link) : '', fingerprint: text.slice(0, 240) };
    });
    let eligible = 0;
    let clicked = 0;
    let revealed = 0;
    let alreadyVisible = 0;
    let skipped = 0;
    let noButton = 0;
    let failed = 0;
    let stopped = false;
    let blockedReason = '';
    for (const target of targets) {
      if (globalThis.__contactOutBatchStopRequested) { stopped = true; break; }
      const blocker = detectContactOutBlocker();
      if (blocker) { blockedReason = blocker.reason; break; }
      const resolveCard = () => profileCardsForReview().find(card => {
        if (target.linkedin) return linksIn(card).some(link => link.href === target.linkedin);
        const text = visibleText(card);
        return target.name ? text.includes(target.name) : text.includes(target.fingerprint);
      });
      const card = resolveCard();
      if (!card) { skipped++; continue; }
      if (!cardMatchesRevealScope(card, scope)) { skipped++; continue; }
      const row = rowContainerFor(card);
      const button = viewEmailButtonIn(row);
      const beforeEmails = api.emailsFromText(visibleText(row));
      if (!button) {
        if (beforeEmails.length) alreadyVisible++; else noButton++;
        continue;
      }
      eligible++;
      try {
        try { button.scrollIntoView({ block: 'center', behavior: 'instant' }); } catch { /* ignore */ }
        button.click();
        clicked++;
        const deadline = Date.now() + cardTimeoutMs;
        let cardDone = false;
        while (Date.now() < deadline) {
          if (await interruptiblePause(150)) { stopped = true; break; }
          const postBlocker = detectContactOutBlocker();
          if (postBlocker) { blockedReason = postBlocker.reason; break; }
          const current = resolveCard();
          if (!current) continue;
          const currentRow = rowContainerFor(current);
          const nowEmails = api.emailsFromText(visibleText(currentRow));
          if (nowEmails.length > beforeEmails.length || !viewEmailButtonIn(currentRow)) {
            await interruptiblePause(200);
            cardDone = true;
            break;
          }
        }
        if (stopped || blockedReason) break;
        const finalCard = resolveCard();
        const finalRow = finalCard ? rowContainerFor(finalCard) : row;
        const afterEmails = finalRow ? api.emailsFromText(visibleText(finalRow)) : [];
        if (cardDone && afterEmails.length > beforeEmails.length) revealed++; else failed++;
      } catch { failed++; }
      const jitter = delayMinMs + Math.round(Math.random() * (delayMaxMs - delayMinMs));
      if (await interruptiblePause(jitter)) { stopped = true; break; }
    }
    return { scanned: targets.length, eligible, clicked, revealed, alreadyVisible, skipped, noButton, failed, stopped, blockedReason };
  };
  globalThis.goToNextContactOutPage = async function (options = {}) {
    if (!/(^|\.)contactout\.com$/i.test(location.hostname)) throw new Error('请在 ContactOut 搜索结果页使用。');
    const blocker = detectContactOutBlocker();
    if (blocker) return { moved: false, reason: 'blocked', blockedReason: blocker.reason };
    if (globalThis.__contactOutBatchStopRequested) return { moved: false, reason: 'stopped' };
    const { control, disabled, pageText: currentText } = findNextPageControl();
    if (!control) return { moved: false, reason: 'not-found' };
    if (disabled) return { moved: false, reason: 'last-page' };
    const prevSig = options.previousSignature ?? globalThis.contactOutReviewSignature();
    const prevPageText = options.previousPageText ?? currentText;
    const prevUrl = options.previousUrl ?? location.href;
    const timeoutMs = Math.max(1000, Number(options.timeoutMs ?? 15000));
    const stableMs = Math.max(150, Number(options.stableMs ?? 500));
    try { control.scrollIntoView({ block: 'center', behavior: 'instant' }); } catch { /* ignore */ }
    control.click();
    const deadline = Date.now() + timeoutMs;
    let changed = false;
    let lastSig = '';
    let stableSince = 0;
    while (Date.now() < deadline) {
      if (await interruptiblePause(200)) return { moved: false, reason: 'stopped' };
      const postBlocker = detectContactOutBlocker();
      if (postBlocker) return { moved: false, reason: 'blocked', blockedReason: postBlocker.reason };
      const sig = globalThis.contactOutReviewSignature();
      const { pageText: nextText } = findPaginationInfo();
      const cards = profileCardsForReview();
      if ((sig && sig !== prevSig) || (nextText && nextText !== prevPageText) || location.href !== prevUrl) {
        changed = true;
      }
      if (changed && cards.length > 0) {
        if (sig !== lastSig) { lastSig = sig; stableSince = Date.now(); }
        else if (Date.now() - stableSince >= stableMs) {
          return { moved: true, pageText: nextText, cardCount: cards.length };
        }
      }
    }
    return { moved: false, reason: 'timeout' };
  };
})();
