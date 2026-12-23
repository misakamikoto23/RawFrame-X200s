/* RawFrame Engineering Docs — Interactive Runtime v2
 * - Hydrates unified sidebar, breadcrumbs, Prev/Next pager from site-manifest.js
 * - Global cross-page search via native <dialog>.showModal() (/ or Cmd/Ctrl+K)
 * - In-page TOC with scrollspy (CSS scroll-target-group + IntersectionObserver fallback)
 * - Accessible tabs (hidden="until-found" + beforematch + keyboard arrows)
 * - Multi-facet table/card filters & mobile drawer with inert background
 */
(() => {
  const manifest = window.RAWFRAME_DOCS;
  const body = document.body;
  const docId = body.dataset.docId || "";
  const rootPrefix = (body.dataset.docRoot || ".").replace(/\/$/, "");
  const hrefFor = (relPath) => (rootPrefix === "." ? relPath : `${rootPrefix}/${relPath}`);

  const allNavItems = manifest
    ? manifest.groups.flatMap((g) => g.items.map((item) => ({ ...item, group: g.label })))
    : [];
  const allPages = manifest
    ? [...allNavItems, ...(manifest.snapshots || []).map((s) => ({ ...s, group: "历史快照" }))]
    : [];
  const currentPage = allPages.find((p) => p.id === docId) || null;

  /* 1. Hydrate Unified Sidebar */
  const sidebar = document.getElementById("sidebar");
  if (sidebar && manifest) {
    const navHtml = manifest.groups
      .map((group) => {
        const items = group.items
          .map((item) => {
            const active = item.id === docId ? ' aria-current="page"' : "";
            return `<li><a class="nav-link" href="${hrefFor(item.path)}"${active}><span class="nav-dot" aria-hidden="true"></span><span>${item.title}</span></a></li>`;
          })
          .join("");
        return `<div class="nav-group"><div class="nav-label">${group.label}</div><ul class="nav-list">${items}</ul></div>`;
      })
      .join("");

    const snapshotLinks = (manifest.snapshots || [])
      .map((snap) => {
        const active = snap.id === docId ? ' aria-current="page"' : "";
        return `<li><a class="nav-link" href="${hrefFor(snap.path)}"${active}><span class="nav-dot" aria-hidden="true"></span><span>${snap.title}</span></a></li>`;
      })
      .join("");

    sidebar.innerHTML = `
      <div class="sidebar-head">
        <a class="brand" href="${hrefFor("index.html")}" aria-label="原帧 RAW 工程文档首页">
          <span class="brand-mark" aria-hidden="true">RF</span>
          <span>
            <span class="brand-name">${manifest.siteName}</span>
            <span class="brand-subtitle">${manifest.siteSubtitle}</span>
          </span>
        </a>
        <button type="button" class="drawer-close" id="drawer-close" aria-label="关闭导航菜单">✕</button>
      </div>
      <search>
        <button type="button" class="search-trigger" id="open-search-side" aria-label="全站搜索文档">
          <span aria-hidden="true">⌕</span>
          <span>全站搜索文档…</span>
          <kbd class="search-trigger-kbd">/</kbd>
        </button>
      </search>
      <nav aria-label="主导航">
        ${navHtml}
        <div class="nav-group">
          <div class="nav-label">冻结快照 · Snapshots</div>
          <ul class="nav-list">${snapshotLinks}</ul>
        </div>
      </nav>
      <div class="side-foot">
        <strong>工程文档 · v${manifest.baseline.appVersion}</strong><br>
        Core ${manifest.baseline.coreVersion} · 更新 ${manifest.baseline.updated}<br>
        <a href="${hrefFor("governance.html")}">随改随更维护指南 →</a>
      </div>
    `;
  }

  /* 2. Hydrate Breadcrumbs & Prev/Next Pager */
  const crumbOl = document.querySelector(".breadcrumb ol");
  if (crumbOl && currentPage) {
    const parts = [
      `<li><a href="${hrefFor("index.html")}">工程文档</a></li>`
    ];
    if (currentPage.id !== "index") {
      parts.push(`<li><span>${currentPage.group.split(" · ")[0]}</span></li>`);
      parts.push(`<li><a href="${hrefFor(currentPage.path)}" aria-current="page">${currentPage.title}</a></li>`);
    } else {
      parts[0] = `<li><a href="${hrefFor("index.html")}" aria-current="page">工程文档 · 总览</a></li>`;
    }
    crumbOl.innerHTML = parts.join("");
  }

  const pagerHost = document.getElementById("doc-pager");
  if (pagerHost && currentPage) {
    const idx = allNavItems.findIndex((p) => p.id === docId);
    if (idx >= 0) {
      const prev = idx > 0 ? allNavItems[idx - 1] : null;
      const next = idx < allNavItems.length - 1 ? allNavItems[idx + 1] : null;
      pagerHost.innerHTML = `
        ${prev ? `<a class="pager-link prev" href="${hrefFor(prev.path)}"><small>← 上一篇</small><strong>${prev.title}</strong></a>` : "<div></div>"}
        ${next ? `<a class="pager-link next" href="${hrefFor(next.path)}"><small>下一篇 →</small><strong>${next.title}</strong></a>` : "<div></div>"}
      `;
    }
  }

  /* 3. Mobile Navigation Drawer (with inert main + focus management) */
  const menuToggle = document.querySelector(".menu-toggle");
  const workspace = document.querySelector(".workspace");
  let backdrop = document.querySelector(".drawer-backdrop");
  if (!backdrop && sidebar) {
    backdrop = document.createElement("div");
    backdrop.className = "drawer-backdrop";
    backdrop.setAttribute("aria-hidden", "true");
    document.body.appendChild(backdrop);
  }
  const drawerClose = document.getElementById("drawer-close");

  const setDrawer = (open) => {
    if (!sidebar) return;
    sidebar.classList.toggle("is-open", open);
    if (backdrop) backdrop.classList.toggle("is-visible", open);
    if (menuToggle) menuToggle.setAttribute("aria-expanded", String(open));
    if (workspace) workspace.inert = open && window.matchMedia("(max-width: 840px)").matches;
    if (open && drawerClose) {
      drawerClose.focus();
    } else if (!open && menuToggle && document.activeElement && sidebar.contains(document.activeElement)) {
      menuToggle.focus();
    }
  };

  if (menuToggle) menuToggle.addEventListener("click", () => setDrawer(!sidebar.classList.contains("is-open")));
  if (drawerClose) drawerClose.addEventListener("click", () => setDrawer(false));
  if (backdrop) backdrop.addEventListener("click", () => setDrawer(false));
  window.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && sidebar && sidebar.classList.contains("is-open")) {
      e.preventDefault();
      setDrawer(false);
    }
  }, true);

  /* 4. Global Cross-Page Search Modal (<dialog>) */
  let searchDialog = document.getElementById("site-search-dialog");
  if (!searchDialog && manifest) {
    searchDialog = document.createElement("dialog");
    searchDialog.id = "site-search-dialog";
    searchDialog.className = "search-dialog";
    searchDialog.setAttribute("closedby", "any");
    searchDialog.setAttribute("aria-label", "全站文档搜索");
    searchDialog.innerHTML = `
      <div class="search-dialog-head">
        <span aria-hidden="true">⌕</span>
        <label class="visually-hidden" for="global-search-input">搜索全部工程文档与章节</label>
        <input id="global-search-input" type="search" placeholder="搜索页面、章节、设备、Schema、ADR 或竞品…">
        <button type="button" class="search-dialog-close" id="global-search-close">关闭</button>
      </div>
      <div class="search-results" id="global-search-results" role="region" aria-label="搜索结果" aria-live="polite"></div>
      <div class="search-dialog-foot">
        <span>支持跨页面即时检索 · 零外部依赖</span>
        <span>快捷键：/ 或 ⌘K 打开 · Esc 关闭</span>
      </div>
    `;
    document.body.appendChild(searchDialog);
  }

  const searchInput = document.getElementById("global-search-input");
  const searchResults = document.getElementById("global-search-results");
  const searchClose = document.getElementById("global-search-close");

  const renderSearchResults = (rawQuery) => {
    if (!searchResults || !manifest) return;
    const q = rawQuery.trim().toLowerCase();
    const tokens = q ? q.split(/\s+/).filter(Boolean) : [];

    const pageHits = allPages.filter((p) => {
      if (!tokens.length) return true;
      const hay = `${p.title} ${p.kicker} ${p.summary} ${p.keywords || ""}`.toLowerCase();
      return tokens.every((t) => hay.includes(t));
    });

    const sectionHits = tokens.length
      ? (manifest.sectionsIndex || []).filter((s) => {
          const hay = `${s.title} ${s.keywords || ""} ${s.page}`.toLowerCase();
          return tokens.every((t) => hay.includes(t));
        })
      : [];

    const localHeadings = tokens.length
      ? [...document.querySelectorAll("main h2[id], main h3[id]")].filter((h) => {
          const section = h.closest("section") || h.parentElement;
          const hay = `${h.textContent} ${section ? section.textContent.slice(0, 600) : ""}`.toLowerCase();
          return tokens.every((t) => hay.includes(t));
        })
      : [];

    const chunks = [];
    pageHits.slice(0, 10).forEach((p) => {
      chunks.push(`
        <a class="search-result-item" href="${hrefFor(p.path)}">
          <div class="search-result-title"><span class="tag">${p.kicker}</span><span>${p.title}</span></div>
          <div class="search-result-sub">${p.summary}</div>
        </a>
      `);
    });
    sectionHits.slice(0, 8).forEach((s) => {
      chunks.push(`
        <a class="search-result-item" href="${hrefFor(s.page)}#${s.anchor}">
          <div class="search-result-title"><span class="tag">章节</span><span>${s.title}</span></div>
          <div class="search-result-sub">${s.page}#${s.anchor}</div>
        </a>
      `);
    });
    localHeadings.slice(0, 5).forEach((h) => {
      chunks.push(`
        <a class="search-result-item" href="#${h.id}">
          <div class="search-result-title"><span class="tag">本页</span><span>${h.textContent.trim()}</span></div>
          <div class="search-result-sub">跳转到当前页 #${h.id}</div>
        </a>
      `);
    });

    searchResults.innerHTML = chunks.length
      ? chunks.join("")
      : `<div class="empty-state" style="display:block">未找到与 “${rawQuery.replace(/[<>&"]/g, "")}” 匹配的页面或章节。</div>`;
  };

  const openSearch = () => {
    if (!searchDialog) return;
    if (sidebar && sidebar.classList.contains("is-open")) setDrawer(false);
    if (!searchDialog.open) searchDialog.showModal();
    renderSearchResults(searchInput ? searchInput.value : "");
    if (searchInput) {
      searchInput.focus();
      searchInput.select();
    }
  };

  ["open-search-side", "open-search-top"].forEach((id) => {
    const btn = document.getElementById(id);
    if (btn) btn.addEventListener("click", openSearch);
  });
  if (searchClose && searchDialog) {
    searchClose.addEventListener("click", () => searchDialog.close());
  }
  if (searchDialog) {
    searchDialog.addEventListener("keydown", (e) => {
      if (e.key === "Escape") {
        e.preventDefault();
        searchDialog.close();
      }
    });
    searchDialog.addEventListener("click", (e) => {
      if (e.target === searchDialog) searchDialog.close();
    });
    searchDialog.addEventListener("click", (e) => {
      const link = e.target.closest("a.search-result-item");
      if (link && link.getAttribute("href").startsWith("#")) {
        searchDialog.close();
      }
    });
  }
  if (searchInput) {
    searchInput.addEventListener("input", () => renderSearchResults(searchInput.value));
  }
  document.addEventListener("keydown", (e) => {
    const tag = (document.activeElement && document.activeElement.tagName) || "";
    const editing = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";
    if (((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") || (!editing && e.key === "/")) {
      e.preventDefault();
      openSearch();
    }
  });

  /* 5. Auto In-Page Table of Contents + Scrollspy (CSS scroll-target-group + IO fallback) */
  const tocNav = document.getElementById("page-toc-nav");
  if (tocNav) {
    const headings = [...document.querySelectorAll(".content h2[id], .content section[id] > .section-head > h2")];
    const items = [];
    const seen = new Set();
    headings.forEach((h) => {
      const sec = h.closest("section[id]");
      const id = h.id || (sec ? sec.id : "");
      if (!id || seen.has(id)) return;
      seen.add(id);
      if (sec && !sec.hasAttribute("tabindex")) sec.setAttribute("tabindex", "-1");
      items.push({ id, text: h.textContent.trim(), target: document.getElementById(id) });
    });

    if (items.length >= 2) {
      tocNav.innerHTML = items
        .map((it) => `<a class="toc-link" href="#${it.id}">${it.text}</a>`)
        .join("");

      const tocLinks = [...tocNav.querySelectorAll(".toc-link")];
      if (CSS.supports("scroll-target-group: auto")) {
        const syncAria = () => {
          const active = tocNav.querySelector(".toc-link:target-current");
          tocLinks.forEach((link) => {
            link.setAttribute("aria-current", link === active ? "true" : "false");
          });
        };
        syncAria();
        document.addEventListener("scrollend", syncAria);
      } else {
        const observer = new IntersectionObserver(
          (entries) => {
            entries.forEach((entry) => {
              if (!entry.isIntersecting) return;
              const activeHref = `#${entry.target.id}`;
              tocLinks.forEach((link) => {
                const match = link.getAttribute("href") === activeHref;
                link.classList.toggle("target-current", match);
                link.setAttribute("aria-current", match ? "true" : "false");
              });
            });
          },
          { rootMargin: "-18% 0px -68% 0px", threshold: 0 }
        );
        items.forEach((it) => { if (it.target) observer.observe(it.target); });
      }
    } else {
      const tocAside = tocNav.closest(".page-toc");
      if (tocAside) tocAside.remove();
      const layout = document.querySelector(".page-layout");
      if (layout) layout.classList.add("no-toc");
    }
  }

  /* 6. Accessible Tabs with hidden="until-found", beforematch, and keyboard arrows */
  document.querySelectorAll("[data-tabs]").forEach((container) => {
    const tabs = [...container.querySelectorAll('[role="tab"]')];
    const panels = [...container.querySelectorAll('[role="tabpanel"]')];
    if (!tabs.length || tabs.length !== panels.length) return;

    const selectTab = (index, moveFocus = false) => {
      tabs.forEach((tab, i) => {
        const active = i === index;
        tab.setAttribute("aria-selected", String(active));
        tab.tabIndex = active ? 0 : -1;
        if (active && moveFocus) tab.focus();
      });
      panels.forEach((panel, i) => {
        if (i === index) {
          panel.removeAttribute("hidden");
        } else {
          panel.hidden = "until-found";
        }
      });
    };

    tabs.forEach((tab, i) => {
      tab.addEventListener("click", () => selectTab(i, false));
      tab.addEventListener("keydown", (e) => {
        let next = null;
        if (e.key === "ArrowRight") next = (i + 1) % tabs.length;
        else if (e.key === "ArrowLeft") next = (i - 1 + tabs.length) % tabs.length;
        else if (e.key === "Home") next = 0;
        else if (e.key === "End") next = tabs.length - 1;
        if (next !== null) {
          e.preventDefault();
          selectTab(next, true);
        }
      });
    });

    panels.forEach((panel, i) => {
      panel.addEventListener("beforematch", () => selectTab(i, false));
    });

    // Sync initial tab from URL hash if matching a tab or panel id
    const hash = location.hash.slice(1);
    const hashIdx = hash ? tabs.findIndex((t, i) => t.id === hash || panels[i].id === hash) : -1;
    selectTab(hashIdx >= 0 ? hashIdx : 0, false);
  });

  /* 7. Generic Declarative Multi-Filter Engine ([data-filter-group]) */
  document.querySelectorAll("[data-filter-group]").forEach((groupEl) => {
    const groupName = groupEl.dataset.filterGroup;
    const rows = [...document.querySelectorAll(`[data-filter-item="${groupName}"]`)];
    const selects = [...groupEl.querySelectorAll("select[data-filter-key]")];
    const textInput = groupEl.querySelector("input[data-filter-text]");
    const countEl = groupEl.querySelector("[data-filter-count]");
    const emptyEl = document.querySelector(`[data-filter-empty="${groupName}"]`);

    const apply = () => {
      const q = textInput ? textInput.value.trim().toLowerCase() : "";
      let shown = 0;
      rows.forEach((row) => {
        let ok = true;
        for (const sel of selects) {
          const val = sel.value;
          const key = sel.dataset.filterKey;
          if (val !== "all" && row.dataset[key] !== val) {
            ok = false;
            break;
          }
        }
        if (ok && q) {
          const hay = ((row.dataset.keywords || "") + " " + row.textContent).toLowerCase();
          if (!hay.includes(q)) ok = false;
        }
        row.classList.toggle("search-hidden", !ok);
        if (ok) shown++;
      });
      if (countEl) countEl.textContent = `显示 ${shown} / ${rows.length} 项`;
      if (emptyEl) emptyEl.style.display = shown === 0 ? "block" : "none";
    };

    selects.forEach((s) => s.addEventListener("change", apply));
    if (textInput) textInput.addEventListener("input", apply);
    apply();
  });
})();
