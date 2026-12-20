window.MaterialCoverage = (() => {
    const names = {
        PASSPORT: "护照", CV: "简历", DEGREE: "学位证明", EMPLOYMENT: "工作证明",
        PATENTS: "专利", AWARDS: "荣誉证明", PUBLICATIONS: "论文", CONFERENCE: "会议报告", PROJECTS: "项目经历"
    };
    const presets = {ALL:"全部材料状态", FULL:"全套收齐", CORE:"核心齐全", ONLY_CV:"仅简历", ANY:"已有材料", "-ANY":"暂无材料"};
    const labels = Object.keys(names);
    function badge(items = []) {
        const core = labels.slice(0,4).filter(key => items.includes(key)).length;
        const passport = items.includes("PASSPORT");
        const title = items.length === 9 ? "全套收齐" : core === 4 ? "核心齐全" :
            passport ? "已交护照" : !items.length ? "暂无材料" :
            items.length === 1 && items.includes("CV") ? "仅简历" : "其他材料";
        const details = labels.map(key => (items.includes(key) ? "✓ " : "缺 ") + names[key]).join(" · ");
        return '<span class="coverage-pill" data-ready="' + passport + '" data-empty="' + (!items.length) + '" title="' + details + '">' +
            title + (items.length && core < 4 ? " · 核心 " + core + "/4" : "") + '</span>';
    }
    function set(button, value) {
        const terms = value.split(",");
        const first = terms[0];
        const label = presets[first] || (first.startsWith("-") ? "缺" + names[first.slice(1)] : "已交" + names[first]);
        button.dataset.filter = value;
        button.textContent = (value === "ALL" ? "材料" : label) + (terms.length > 1 ? " +" + (terms.length-1) : "") + " ▾";
        button.classList.toggle("coverage-active", value !== "ALL");
    }
    function open(button, apply) {
        const dialog = document.createElement("dialog");
        dialog.className = "coverage-dialog";
        dialog.setAttribute("aria-label","材料筛选");
        dialog.innerHTML = '<form method="dialog"><header><strong>材料筛选</strong><button value="cancel" type="button" aria-label="关闭">×</button></header>' +
            '<label>收齐情况<select name="preset">' + Object.entries(presets).map(([key,label]) =>
                '<option value="'+key+'">'+label+'</option>').join("") + '</select></label>' +
            labels.map(key => '<label>'+names[key]+'<select name="'+key+'"><option value="">不限</option><option value="'+key+'">已交</option><option value="-'+key+'">缺少</option></select></label>').join("") +
            '<footer><button class="button" type="reset">重置</button><button class="button primary" value="apply">应用筛选</button></footer></form>';
        const form = dialog.querySelector("form");
        form.querySelector("header button").onclick = () => dialog.close();
        for (const term of (button.dataset.filter || "ALL").split(",")) {
            form.elements[presets[term] ? "preset" : term.replace(/^-/,"")].value = term;
        }
        dialog.onclose = () => dialog.remove();
        form.onsubmit = event => {
            event.preventDefault();
            dialog.close();
            if (!button.isConnected) return;
            const terms = Array.from(new FormData(form).values()).filter(v => v && v !== "ALL");
            apply(terms.join(",") || "ALL");
        };
        document.body.append(dialog);
        dialog.showModal();
    }
    async function showSources(container, contactId, key) {
        const tags = key === "CV" ? ["简历CV"] : key === "PATENTS" ? ["专利", "专利材料"] : [names[key]];
        async function read(mode, tag) {
            const files = [];
            for (let page = 0; ; page++) {
                const query = new URLSearchParams({mode, tag, page, size:100});
                const data = await api("/api/expert-contacts/" + contactId + "/materials?" + query);
                files.push(...data.items);
                if (!data.items.length || files.length >= data.total) return files;
            }
        }
        const list = document.createElement("section");
        container.replaceChildren(list);
        list.textContent = "正在查询来源文件…";
        try {
            const results = await Promise.all(tags.flatMap(tag => ["ORIGINAL","PARSED"].map(mode => read(mode, tag))));
            const files = new Map(results.flat().map(file => [file.attachmentId, file]));
            list.textContent = names[key] + " · " + files.size + " 份来源文件";
            for (const file of files.values()) {
                const line = document.createElement("div");
                const source = file.parentAttachmentId ? "解析文件" : "原始文件";
                const stored = file.storageState === "STORED" ? "已入库" : "未入库";
                line.textContent = file.fileName + " · #" + file.attachmentId + " · " + source + " · " + stored;
                list.append(line);
            }
        } catch {
            list.textContent = "来源文件加载失败，请重试";
        }
    }

    async function detail(row) {
        const target = row?.querySelector(".coverage-detail");
        if (!target) return;
        const sequence = target.sequence = (target.sequence || 0) + 1;
        try {
            const items = await api("/api/expert-contacts/" + Number(row.dataset.contactId) + "/material-coverage");
            if (target.sequence !== sequence || !target.isConnected) return;
            target.innerHTML = badge(items) + " 已收 " + items.length + '/9 类<div>' + labels.map(key =>
                '<button type="button" data-key="'+key+'" data-ready="'+items.includes(key)+'">'+
                (items.includes(key) ? "✓ " : "缺 ")+names[key]+'</button>').join("") +
                '</div><aside></aside><button type="button" class="button small">查看附件资料 ›</button>';
            for (const button of target.querySelectorAll("[data-key]")) {
                button.onclick = () => showSources(target.querySelector("aside"), Number(row.dataset.contactId), button.dataset.key);
            }
            target.lastElementChild.onclick = () => {
                row.closest("details").open = false;
                document.querySelector('#view-contacts [data-sub-tab="attachments"]')?.click();
            };
        } catch {
            if (target.sequence === sequence) target.textContent = "材料汇总加载失败";
        }
    }
    document.addEventListener("toggle", event => {
        if (event.target.open && event.target.matches?.(".fp-material-menu")) detail(event.target.querySelector("#expertMaterialRow"));
    }, true);
    return { open, set, badge, detail };
})();
