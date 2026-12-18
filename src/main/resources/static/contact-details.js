/* Contact detail layout approved in the 2026-10-12 preview. Native controls retain their owners. */
function initContactDetailsLayout() {
 'use strict';
 expertContactSharedNoteSectionTemplate=()=>'<section class="ec-section" data-role="expert-shared-note" aria-label="收发件箱备注"><div class="ec-text" data-role="note-content"></div><span class="ec-error" role="alert" hidden></span></section>';
 const presets=[...document.querySelectorAll('.layout-preset-btn')];
 function markPreset(id){presets.forEach(button=>{button.classList.toggle('fp-preset-active',button.id===id);button.setAttribute('aria-pressed',String(button.id===id));});}
 markPreset(!localStorage.getItem('contacts-list-width')||Number(localStorage.getItem('contacts-list-width'))===500?'btnLayoutWideList':'');
 presets.forEach(button=>button.addEventListener('click',()=>markPreset(button.id)));
 document.getElementById('contactsLayoutResizer')?.addEventListener('pointermove',event=>{if(event.buttons)markPreset('');});
 const originalSection=expertManualProfileSectionTemplate;
 const nativeShell=expertManualProfileShellTemplate,nativeJump=expertManualProfileJump;
 expertManualProfileShellTemplate=function(context){
  if(context?.delegated)return nativeShell(context);
  const groups=EXPERT_MANUAL_PROFILE_GROUPS, matching=groups.find(g=>g.key==='matching'),other=groups.filter(g=>g.key!=='matching');
  return expertContactSharedNoteSectionTemplate()+originalSection(matching)+
   `<section class="ec-section fp-profile"><nav class="ec-nav" aria-label="联系详情分组"><h3>专家资料</h3><div class="fp-pill-nav">${other.map(g=>`<button type="button" class="button fp-pill-btn ${g.key==='identity'?'secondary':''}" aria-pressed="${g.key==='identity'}" data-ec-jump="${g.key}">${g.label}</button>`).join('')}<button class="button fp-pill-btn" type="button" data-ec-jump="contact-info" aria-pressed="false">联系信息</button></div><button class="button small fp-meeting-jump" type="button" data-meeting-jump>会议记录 ↓</button><button class="button small fp-nav-edit" type="button" data-fp-nav-edit>编辑</button></nav>${other.map(g=>originalSection(g).replace('<section ',`<section ${g.key==='identity'?'':'hidden '}`)).join('')}<section class="fp-contact-info" data-fp-info hidden><div class="metadata-grid"></div></section></section>`+
   '<div data-meeting-records></div>'+groups.map(expertManualProfileEditorTemplate).join('');
 };
 expertManualProfileJump=function(session,key){
  if(session.delegated)return nativeJump(session,key);
  if(key==='matching')return session.editors.get(key)?.section.scrollIntoView({block:'nearest'});
  const info=session.host.querySelector('[data-fp-info]');if(info)info.hidden=key!=='contact-info';
  const infoButton=session.host.querySelector('[data-ec-jump="contact-info"]');infoButton?.classList.toggle('secondary',key==='contact-info');infoButton?.setAttribute('aria-pressed',String(key==='contact-info'));
  const navEdit=session.host.querySelector('[data-fp-nav-edit]');if(navEdit)navEdit.hidden=key==='contact-info';
  for(const g of EXPERT_MANUAL_PROFILE_GROUPS.filter(g=>g.key!=='matching')){
   const section=session.editors.get(g.key)?.section;if(section)section.hidden=g.key!==key;
   const button=session.host.querySelector(`[data-ec-jump="${g.key}"]`);button?.classList.toggle('secondary',g.key===key);button?.setAttribute('aria-pressed',String(g.key===key));
  }
 };
 // Rearrange existing nodes; native controls, asynchronous targets and handlers survive.
 function reorganizeContactPanel(root,session){
  const detail=session.host.closest('.detail'),contact=session.host.closest('[data-panel="contact"]');
  if(!detail||!contact)return;
  const tabs=detail.querySelector('.detail-sub-tabs');
  const panels={};let after=tabs.querySelector('[data-sub-tab="contact"]');
  for(const [key,label] of [['followup','跟进记录'],['attachments','附件资料']]){
   const button=document.createElement('button');button.type='button';button.className='detail-sub-tab';button.dataset.subTab=key;button.textContent=label;after.after(button);after=button;
   const panel=document.createElement('div');panel.className='detail-tab-panel fp-'+key;panel.dataset.panel=key;panel.hidden=true;detail.append(panel);panels[key]=panel;
  }
  for(const child of [...contact.children])if(child!==session.host)panels.followup.append(child);
  const info=session.host.querySelector('[data-fp-info] .metadata-grid');
  for(const card of [...panels.followup.querySelectorAll('.metadata-card')]){
   const label=card.querySelector('.metadata-card-header')?.textContent.trim()||'';
   if(/^(ORCID|国家 \/ 地区|国家 \/ 国籍|年龄 \/ 学历|当前单位 \/ 机构|专业关键词|邮箱别名)$/.test(label))info.append(card);
  }
  const docs=panels.followup.querySelector('#expertDocumentsSection');if(docs)panels.attachments.append(docs);
  // The no-contact presentation also has its own materials host.
  for(const host of [...panels.followup.querySelectorAll('.expert-materials')])panels.attachments.append(host);
  for(const grid of panels.followup.querySelectorAll('.metadata-grid'))if(!grid.children.length)grid.remove();
  for(const card of [...panels.followup.querySelectorAll('.metadata-card')]){
   const label=card.querySelector('.metadata-card-header')?.textContent.trim()||'';
   if(label==='阶段流转历史'||card.id==='expertOperatorLogsSection'){
    const fold=document.createElement('details');fold.className='fp-history span-all';const summary=document.createElement('summary');summary.textContent=label||'操作日志';card.before(fold);fold.append(summary,card);
   }
  }
  if(!panels.attachments.children.length)panels.attachments.innerHTML='<div class="metadata-card">暂无附件资料</div>';
  const back=root.querySelector('.back-to-list'),header=detail.querySelector('.expert-profile-header');
  if(back&&header){back.textContent='‹ 返回';header.prepend(back);}
  const note=session.host.querySelector('[data-role="expert-shared-note"]');
  if(note&&header){
   note.classList.add('fp-header-note');
   const subP=header.querySelector('.expert-header-info p');
   if(subP){
    let metaRow=header.querySelector('.fp-sub-meta-row');
    if(!metaRow&&subP.parentNode){
     metaRow=document.createElement('div');
     metaRow.className='fp-sub-meta-row';
     subP.parentNode.insertBefore(metaRow,subP);
     metaRow.appendChild(subP);
    }
    if(metaRow)metaRow.appendChild(note);
   }else{
    header.after(note);
   }
  }
  const workflow=document.createElement('details');workflow.className='fp-workflow';
  const workflowSummary=document.createElement('summary');workflowSummary.textContent='流程状态与日志';workflow.append(workflowSummary);
  for(const child of [...panels.followup.children])workflow.append(child);
  ContactHistory.mount(panels.followup,session);
  panels.followup.prepend(workflow);
  activateDetailSubTab(tabs.querySelector('[data-sub-tab="contact"]'));
  const material=document.getElementById('expertMaterialRow'),main=document.querySelector('#contactHeadActions .contact-head-main-row');
  if(material&&main&&!material.closest('details')){
   const fold=document.createElement('details');fold.className='fp-material-menu';const summary=document.createElement('summary');summary.className='button';summary.textContent='材料状态 ▾';fold.append(summary,material);main.append(fold);
  }
 }
 const nativeActivate=activateDetailSubTab;
 activateDetailSubTab=function(button){nativeActivate(button);if(button?.dataset.subTab==='followup')ContactHistory.activate(button.closest('.detail').querySelector('[data-panel="followup"]'));};
 // Meeting records own video uploads; the retired standalone video panel is not mounted.
 mountExpertMeetingVideos=function(){return null;};
 const nativeMount=mountExpertManualProfile;
 mountExpertManualProfile=function(root,context){
  const session=nativeMount(root,context);if(!session)return session;
  if(session.delegated)return session;
  reorganizeContactPanel(root,session);
  ExpertMeetingRecords.mount(session);
  session.host.querySelector('[data-meeting-jump]')?.addEventListener('click',()=>session.host.querySelector('[data-meeting-records]').scrollIntoView({block:'start',behavior:'smooth'}));
  session.host.querySelector('[data-fp-nav-edit]')?.addEventListener('click',()=>{
   const activeEdit=session.host.querySelector('.fp-profile>.ec-section:not([hidden]) [data-ec-edit]');
   if(activeEdit)activeEdit.click();
  });
  return session;
 };
 const nativeUnmount=unmountExpertManualProfileSession;
 unmountExpertManualProfileSession=function(session){if(session&&!session.closed&&!session.delegated)ExpertMeetingRecords.unmount();return nativeUnmount(session)};
 const listProfiles=new Map(),listNotes=new Map();
 function pruneCache(cache,limit=500){while(cache.size>limit)cache.delete(cache.keys().next().value);}
 function cachedRead(cache,key,url){if(!cache.has(key)){const pending=api(url).catch(e=>{if(cache.get(key)===pending)cache.delete(key);throw e});cache.set(key,pending);}return cache.get(key);}
 function matchingText(profile,name){return expertManualProfileFieldDisplay(EXPERT_MANUAL_PROFILE_FIELD_INDEX.get(name),profile);}
 function updateRowProfile(row,profile,contact){
  row.querySelector('[data-list-research]').textContent=matchingText(profile,'researchAbility');
  row.querySelector('[data-list-match]').textContent=matchingText(profile,'companyMatchStatus');
  const idg=profile?.identity||{},ed=profile?.education||{},tech=profile?.technology||{},mat=profile?.matching||{};
  const zhEl=row.querySelector('[data-wide-zh-name]');
  if(zhEl){
   const zh=(idg.chineseName||'').trim();
   const dn=(contact?.displayName||'').trim();
   zhEl.textContent=(zh&&zh!==dn)?zh:'';
  }
  const srcEl=row.querySelector('[data-wide-source]');
  if(srcEl){
   const sc=(idg.sourceCountry||'').trim();
   const nat=(idg.nationality||'').trim();
   const birth=(idg.birthDateText||'').trim();
   const parts=[];
   if(sc)parts.push(sc);
   if(nat&&nat!==sc)parts.push(`国籍:${nat}`);
   if(birth)parts.push(birth);
   const txt=sc?parts.join(' · '):'来源国家未填'+(nat?` · 国籍:${nat}`:'');
   srcEl.textContent=txt;
   srcEl.title=txt;
   srcEl.classList.toggle('is-missing',!sc);
  }
  const orgEl=row.querySelector('[data-wide-org]');
  if(orgEl){
   const org=(ed.postdocOrganization||ed.preChinaOrganization||contact?.employment||'').trim();
   const title=(ed.professionalTitle||'').trim();
   const txt=[org,title].filter(Boolean).join(' · ')||'未填写';
   orgEl.textContent=txt;
   orgEl.title=txt;
   orgEl.classList.toggle('is-missing',!org&&!title);
  }
  const indEl=row.querySelector('[data-wide-industry]');
  if(indEl){
   const ind=(tech.industry||idg.keyword||contact?.keyword||'').trim()||'未填写';
   indEl.textContent=ind;
   indEl.title=ind;
  }
  const compEl=row.querySelector('[data-wide-companies]');
  if(compEl){
   const comps=Array.isArray(mat.matchedCompanies)?mat.matchedCompanies.filter(Boolean):[];
   const txt=comps.length?comps.join('、'):'未匹配企业';
   compEl.textContent=txt;
   compEl.title=txt;
  }
 }
 function updateRowNote(row,text){const target=row.querySelector('[data-list-note]');if(target){target.textContent=text||'暂无备注';target.title=text||'暂无备注';}}
 const nativeRenderRows=renderContactListItems;
 renderContactListItems=function(){
  nativeRenderRows();
  const listEl=document.getElementById('contactList');
  const listRect=listEl&&typeof listEl.getBoundingClientRect==='function'?listEl.getBoundingClientRect():null;
  const entries=[...document.querySelectorAll('#contactList .expert-list-item')].map((row,index)=>{
   const contact=state.contacts.find(c=>String(c.orcidId)===row.dataset.orcid);if(!contact)return null;
   const titleEl=row.querySelector('.expert-title');
   if(titleEl&&!titleEl.querySelector('[data-wide-zh-name]')){
    const zhSpan=document.createElement('span');zhSpan.className='fp-wide-zh-name';zhSpan.setAttribute('data-wide-zh-name','');titleEl.appendChild(zhSpan);
   }
   const nameBlock=row.querySelector('.expert-name-block');
   if(nameBlock&&contact.email&&!nameBlock.querySelector('.fp-wide-email')){
    const em=document.createElement('div');em.className='fp-wide-email';em.textContent=contact.email;em.title=contact.email;nameBlock.appendChild(em);
   }
   row.querySelector('.expert-meta').innerHTML='<span>科研能力 <b data-list-research>加载中…</b></span><span>匹配进度 <b data-list-match>加载中…</b></span>';
   const sub=row.querySelector('.expert-row-sub');if(contact.employment&&sub?.firstElementChild?.textContent===contact.employment)sub.firstElementChild.remove();
   const note=document.createElement('div');note.className='fp-list-note';note.innerHTML='<span>备注</span><span data-list-note>加载中…</span>';row.querySelector('.expert-row-main').after(note);
   const wrapper=row.querySelector('.expert-content-wrapper');
   if(wrapper&&!wrapper.querySelector('.fp-wide-summary')){
    const leftCol=document.createElement('div');leftCol.className='fp-row-left';
    while(wrapper.firstChild)leftCol.appendChild(wrapper.firstChild);
    const wide=document.createElement('div');wide.className='fp-wide-summary';
    wide.innerHTML=
     '<div class="fp-wide-cell"><span class="fp-wide-cell-label">来源国家 / 国籍</span><span class="fp-wide-cell-val" data-wide-source>加载中…</span></div>'
     +'<div class="fp-wide-cell"><span class="fp-wide-cell-label">最新任职单位 / 职称</span><span class="fp-wide-cell-val" data-wide-org>加载中…</span></div>'
     +'<div class="fp-wide-cell"><span class="fp-wide-cell-label">专业领域</span><span class="fp-wide-cell-val" data-wide-industry>加载中…</span></div>'
     +'<div class="fp-wide-cell"><span class="fp-wide-cell-label">推荐匹配企业</span><span class="fp-wide-cell-val" data-wide-companies>加载中…</span></div>';
    wrapper.append(leftCol,wide);
   }
   const rect=typeof row.getBoundingClientRect==='function'?row.getBoundingClientRect():null;
   const visible=!listRect||!rect||listRect.height===0||(rect.bottom>=listRect.top-120&&rect.top<=listRect.bottom+120);
   const run=async()=>{
    if(!row.isConnected)return;
    const key=String(contact.orcidId),noteKey=String(contact.contactId);
    const profileRead=cachedRead(listProfiles,key,`/api/experts/manual-profile?expertId=${encodeURIComponent(key)}&level=${encodeURIComponent(contact.indexLevel||document.getElementById('expertIndexLevel').value)}`);
    const noteRead=contact.contactId?cachedRead(listNotes,noteKey,`/api/mail/contact-notes/${contact.contactId}`):null;
    await Promise.allSettled([
     profileRead.then(p=>{if(row.isConnected&&listProfiles.get(key)===profileRead)updateRowProfile(row,p,contact)}).catch(()=>{if(row.isConnected&&!listProfiles.has(key)){row.querySelector('[data-list-research]').textContent='加载失败';row.querySelector('[data-list-match]').textContent='加载失败'}}),
     noteRead?noteRead.then(n=>{if(row.isConnected&&listNotes.get(noteKey)===noteRead)updateRowNote(row,n.note)}).catch(()=>{if(row.isConnected&&!listNotes.has(noteKey))updateRowNote(row,'备注加载失败')}):Promise.resolve(updateRowNote(row,'尚无收发件箱备注'))
    ]);
   };
   return {visible,index,run};
  }).filter(Boolean);
  entries.sort((a,b)=>(b.visible-a.visible)||(a.index-b.index));
  const jobs=entries.map(entry=>entry.run);
  let cursor=0;async function worker(){while(cursor<jobs.length){const job=jobs[cursor++];await job();}}
  for(let i=0;i<Math.min(4,jobs.length);i++)worker();
 };
 const nativeRenderProfile=expertManualProfileRenderValues;
 expertManualProfileRenderValues=function(session){nativeRenderProfile(session);if(session.profile){listProfiles.set(String(session.expertId),Promise.resolve(session.profile));const contact=(state.contacts||[]).find(c=>String(c.orcidId)===String(session.expertId));for(const row of document.querySelectorAll('#contactList .expert-list-item'))if(row.dataset.orcid===String(session.expertId)&&row.querySelector('[data-list-research]'))updateRowProfile(row,session.profile,contact);}};
 const nativeRenderNote=expertContactSharedNoteRender;
 expertContactSharedNoteRender=function(session){nativeRenderNote(session);const note=expertContactSharedNoteState(session);const rootEl=session?.root||session?.host;const noteEl=rootEl?.querySelector('[data-role="expert-shared-note"]');if(noteEl)noteEl.classList.toggle('has-custom-note',Boolean(note&&!note.loading&&!note.error&&String(note.content||'').trim()));if(note&&!note.loading&&!note.error){listNotes.set(String(session.contactId),Promise.resolve({note:note.content}));for(const row of document.querySelectorAll('#contactList .expert-list-item'))if(row.dataset.contactId===String(session.contactId))updateRowNote(row,note.content);}};
 const quick=document.createElement('button');quick.type='button';quick.id='fpInvitedQuick';quick.className='button secondary';quick.textContent='有效 · 已邀约';quick.title='一键设置层级为有效、状态为已邀约；保留其他筛选条件';
 document.getElementById('filterToggleBtn').after(quick);
 function syncQuick(){const active=document.getElementById('expertIndexLevel').value==='APPLICATION'&&document.getElementById('contactStatusFilter').value==='INVITED';quick.classList.toggle('secondary',active);quick.setAttribute('aria-pressed',String(active));}
 quick.addEventListener('click',()=>{document.getElementById('expertIndexLevel').value='APPLICATION';const status=document.getElementById('contactStatusFilter');status.value='INVITED';status.dispatchEvent(new Event('change',{bubbles:true}));syncQuick();});
 document.getElementById('contactsFilterGroup').addEventListener('change',syncQuick);
 const nativeLoadContacts=loadContacts;
 loadContacts=async function(){pruneCache(listProfiles);pruneCache(listNotes);await nativeLoadContacts();syncQuick();};

 // 序号徽章、手动编辑、跨页全选、Excel 导出与脱敏简历导出。
 const selectedExperts=new Map();
 let serialBatchSeq=0;
 const serialCache=new Map();

 function getVisiblePageCheckboxes(){
  return [...document.querySelectorAll('#contactList .expert-list-item')]
   .filter(row=>!row.hidden)
   .map(row=>row.querySelector('.expert-select-cb:not(:disabled)'))
   .filter(Boolean);
 }

 function ensureExportBar(){
  if(typeof window!=='undefined'&&typeof window.isRestrictedAdminMode==='function'&&window.isRestrictedAdminMode())return null;
  const toolbar=document.querySelector('#view-contacts .contacts-toolbar');
  const clearBtn=document.getElementById('contactClearFiltersBtn');
  const actionsGroup=toolbar?toolbar.querySelector('.toolbar-actions'):null;
  const countInfo=document.getElementById('contactCountInfo');
  if(!toolbar&&!countInfo)return null;
  let bar=document.getElementById('fpExportBar');
  if(bar)return bar;
  bar=document.createElement('div');
  bar.id='fpExportBar';
  bar.className='fp-export-bar';
  bar.innerHTML=
   '<div class="fp-export-select-group">'
   +'<label class="fp-export-check"><input type="checkbox" id="fpSelectPageCb"><span>本页全选</span></label>'
   +'<button type="button" class="button small" id="fpSelectAllMatchingBtn">全选全部</button>'
   +'<span class="fp-export-count" id="fpExportSelectedCount">已选 0 人</span>'
   +'<button type="button" class="button small" id="fpClearSelectionBtn" hidden>清空</button>'
   +'</div>'
   +'<div class="fp-export-action-group">'
   +'<button type="button" class="button small primary" id="fpExportExcelBtn">导出 Excel</button>'
   +'<button type="button" class="button small" id="fpExportCvBtn">导出脱敏简历</button>'
   +'</div>';
  if(clearBtn&&toolbar&&clearBtn.parentNode===toolbar)clearBtn.after(bar);
  else if(actionsGroup&&toolbar&&typeof toolbar.insertBefore==='function')toolbar.insertBefore(bar,actionsGroup);
  else if(toolbar)toolbar.appendChild(bar);
  else countInfo.after(bar);

  document.getElementById('fpSelectPageCb').addEventListener('change',e=>{
   const checked=e.target.checked;
   getVisiblePageCheckboxes().forEach(cb=>{
    cb.checked=checked;
    const orcid=cb.dataset.orcid;
    if(!orcid)return;
    if(checked){
     const item=(state.contacts||[]).find(c=>String(c.orcidId)===orcid)||{};
     selectedExperts.set(orcid,{expertId:orcid,contactId:item.contactId||null,displayName:item.displayName||item.email||orcid});
    }else{
     selectedExperts.delete(orcid);
    }
   });
   syncExportSelectionUi();
  });

  document.getElementById('fpSelectAllMatchingBtn').addEventListener('click',()=>selectAllMatchingExperts().catch(err=>showStatus(err.message,'error')));
  document.getElementById('fpClearSelectionBtn').addEventListener('click',()=>{
   selectedExperts.clear();
   document.querySelectorAll('#contactList .expert-select-cb').forEach(cb=>{cb.checked=false;});
   syncExportSelectionUi();
  });
  document.getElementById('fpExportExcelBtn').addEventListener('click',()=>startBatchExport('excel').catch(err=>showStatus(err.message,'error')));
  document.getElementById('fpExportCvBtn').addEventListener('click',()=>startBatchExport('cv').catch(err=>showStatus(err.message,'error')));
  return bar;
 }

 function syncExportSelectionUi(){
  const bar=ensureExportBar();
  if(!bar)return;
  const pageCbs=getVisiblePageCheckboxes();
  pageCbs.forEach(cb=>{
   const orcid=cb.dataset.orcid;
   if(orcid)cb.checked=selectedExperts.has(orcid);
  });
  const checkedOnPage=pageCbs.filter(cb=>cb.checked).length;
  const pageCb=document.getElementById('fpSelectPageCb');
  if(pageCb){
   pageCb.checked=pageCbs.length>0&&checkedOnPage===pageCbs.length;
   pageCb.indeterminate=checkedOnPage>0&&checkedOnPage<pageCbs.length;
  }
  const totalCount=Number(state.contactsTotalHits||0);
  const allBtn=document.getElementById('fpSelectAllMatchingBtn');
  if(allBtn){
   allBtn.textContent=totalCount>0?`全选全部 (${totalCount})`:'全选全部';
   allBtn.disabled=totalCount===0;
  }
  const countEl=document.getElementById('fpExportSelectedCount');
  if(countEl)countEl.textContent=`已选 ${selectedExperts.size} 人`;
  const clearBtn=document.getElementById('fpClearSelectionBtn');
  if(clearBtn)clearBtn.hidden=selectedExperts.size===0;
 }

 function buildCurrentMatchingFilterParams(){
  const params=new URLSearchParams();
  const level=document.getElementById('expertIndexLevel')?.value||'CANDIDATE';
  const operatorStatus=document.getElementById('contactStatusFilter')?.value||'';
  const needsAttention=document.getElementById('contactNeedsAttentionFilter')?.value||'';
  const replyMode=document.getElementById('contactReplyModeFilter')?.value||'';
  const boundRole=document.getElementById('expertBoundRoleFilter')?.value||'';
  const emailDomain=document.getElementById('expertEmailDomainFilter')?.value||'';
  const region=document.getElementById('expertRegionFilter')?.value||'';
  const discipline=document.getElementById('expertDisciplineFilter')?.value||'';
  const tag=document.getElementById('expertTagFilter')?.value||'';
  const sortBy=document.getElementById('expertSortBy')?.value||'';
  const hIndexMin=document.getElementById('expertHIndexMinFilter')?.value||'';
  const citationMin=document.getElementById('expertCitationMinFilter')?.value||'';
  const recentYears=document.getElementById('expertRecentYearsFilter')?.value||'';
  const hasFieldEl=document.getElementById('expertHasFieldFilter');
  const hasField=hasFieldEl?.selectedOptions?Array.from(hasFieldEl.selectedOptions).map(o=>o.value):[];
  const expertTypes=typeof expertTypeActiveValues==='function'?expertTypeActiveValues():[];
  params.set('level',level);
  if(operatorStatus)params.set('operatorStatus',operatorStatus);
  if(needsAttention)params.set('needsAttention',needsAttention);
  if(replyMode)params.set('replyMode',replyMode);
  if(boundRole)params.set('boundRole',boundRole);
  if(emailDomain)params.set('emailDomain',emailDomain);
  if(!(needsAttention||replyMode)){
   if(tag)params.set('tag',tag);
   if(region)params.set('region',region);
   if(discipline)params.set('discipline',discipline);
   if(sortBy)params.set('sortBy',sortBy);
   if(hIndexMin)params.set('hIndexMin',hIndexMin);
   if(citationMin)params.set('citationCountMin',citationMin);
   if(recentYears)params.set('recentYears',recentYears);
   hasField.forEach(f=>params.append('hasField',f));
   expertTypes.forEach(v=>params.append('expertType',v));
  }
  return params;
 }

 async function selectAllMatchingExperts(){
  const btn=document.getElementById('fpSelectAllMatchingBtn');
  const prevText=btn?btn.textContent:'';
  if(btn){btn.disabled=true;btn.textContent='获取中…';}
  try{
   const params=buildCurrentMatchingFilterParams();
   const data=await api(`/api/experts/export/matching-experts?${params}`);
   const items=Array.isArray(data.items)?data.items:[];
   selectedExperts.clear();
   items.forEach(item=>{
    if(item&&item.expertId)selectedExperts.set(String(item.expertId),item);
   });
   syncExportSelectionUi();
   showStatus(`已全选当前筛选结果共 ${selectedExperts.size} 位专家`,'ok');
  }finally{
   if(btn){btn.disabled=false;if(prevText)btn.textContent=prevText;}
   syncExportSelectionUi();
  }
 }

 function applyRowSerialBadge(row,serialCode){
  if(!row||!row.isConnected)return;
  if(serialCode)row.dataset.serial=serialCode;
  else if(row.dataset)delete row.dataset.serial;
  const title=row.querySelector('.expert-title');
  if(!title)return;
  let badge=title.querySelector('[data-list-serial]');
  if(!serialCode){
   if(badge)badge.remove();
   return;
  }
  if(!badge){
   badge=document.createElement('span');
   badge.className='fp-serial-badge';
   badge.setAttribute('data-list-serial','');
   title.prepend(badge);
  }
  badge.textContent=serialCode;
 }

 async function refreshListSerialBadges(){
  const rows=[...document.querySelectorAll('#contactList .expert-list-item')];
  const ids=rows.map(r=>r.dataset.orcid).filter(Boolean);
  if(!ids.length)return;
  const seq=++serialBatchSeq;
  try{
   const resp=await api('/api/experts/serial-numbers/batch-query',{
    method:'POST',
    body:JSON.stringify({expertIds:ids})
   });
   if(seq!==serialBatchSeq)return;
   const map=(resp&&resp.serialNumbers)||{};
   rows.forEach(row=>{
    const id=row.dataset.orcid;
    if(!id)return;
    const code=map[id]||null;
    if(code)serialCache.set(id,code);
    else serialCache.delete(id);
    applyRowSerialBadge(row,code);
   });
   if(typeof filterRenderedContactList==='function'&&(document.getElementById('contactQuickSearch')?.value||'').trim()){
    filterRenderedContactList();
    syncExportSelectionUi();
   }
  }catch(_e){
   // 列表序号徽章读取失败不阻断列表展示
  }
 }

 document.getElementById('contactList')?.addEventListener('change',e=>{
  const cb=e.target.closest('.expert-select-cb');
  if(!cb)return;
  const orcid=cb.dataset.orcid;
  if(!orcid)return;
  if(cb.checked){
   const item=(state.contacts||[]).find(c=>String(c.orcidId)===orcid)||{};
   selectedExperts.set(orcid,{expertId:orcid,contactId:item.contactId||null,displayName:item.displayName||item.email||orcid});
  }else{
   selectedExperts.delete(orcid);
  }
  syncExportSelectionUi();
 });

 const filterContainer=document.getElementById('contactsFilterGroup');
 const clearSelectedOnFilterChange=()=>{
  if(selectedExperts.size===0)return;
  selectedExperts.clear();
  syncExportSelectionUi();
 };
 filterContainer?.addEventListener('change',e=>{
  if(e.target?.id==='expertIndexSize')return;
  clearSelectedOnFilterChange();
 });
 filterContainer?.addEventListener('click',e=>{
  if(e.target.closest('.tag-chip')||e.target.closest('#contactClearFiltersBtn')||e.target.closest('#fpInvitedQuick')){
   clearSelectedOnFilterChange();
  }
 });

 const afterSerialRenderList=renderContactListItems;
 renderContactListItems=function(){
  afterSerialRenderList();
  ensureExportBar();
  syncExportSelectionUi();
  refreshListSerialBadges();
 };

 const SERIAL_EDIT_SVG='<svg viewBox="0 0 24 24" width="11" height="11" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 20h9"/><path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></svg>';

 function isExpertSerialEligible(session,serialCode){
  if(serialCode)return true;
  if(!session||!session.expertId)return false;
  const headLevelEl=document.getElementById('indexLevelSelect');
  const headStatusEl=document.getElementById('operatorStatusSelect');
  const matchesHeadContact=Boolean(session.contactId&&headStatusEl&&String(headStatusEl.dataset?.contactId||'')===String(session.contactId));
  const rowItem=(typeof state==='object'&&Array.isArray(state?.contacts))
   ?state.contacts.find(c=>String(c.orcidId)===String(session.expertId)||(session.contactId&&String(c.contactId??c.id)===String(session.contactId)))
   :null;
  const level=String((matchesHeadContact&&headLevelEl?.value)||session.level||rowItem?.indexLevel||rowItem?.currentIndexLevel||'').trim().toUpperCase();
  const opStatus=String((matchesHeadContact&&headStatusEl?.value)||rowItem?.operatorStatus||'').trim().toUpperCase();
  return level==='APPLICATION'&&opStatus==='INVITED';
 }

 function renderDetailSerialBar(session,serialCode){
  const hostRoot=session.root||session.host;
  const bar=hostRoot?.querySelector('[data-role="fp-serial-bar"]')||session.host?.querySelector('[data-role="fp-serial-bar"]');
  if(!bar)return;
  const eligible=isExpertSerialEligible(session,serialCode);
  bar.hidden=!eligible;
  bar.classList.toggle('is-assigned',Boolean(serialCode));
  const label=bar.querySelector('[data-serial-label]');
  if(label){
   label.textContent=serialCode?serialCode:'序号：未分配';
  }
 }

 function openSerialEditDialog(session,currentCode){
  const dialog=document.createElement('dialog');
  dialog.className='em-upload-dialog fp-serial-dialog';
  dialog.setAttribute('aria-label','编辑专家序号');
  dialog.innerHTML=
   '<form>'
   +'<header class="em-upload-head"><div class="em-upload-title"><h3>编辑专家序号</h3><span class="em-upload-subtitle">当前仅对「有效 · 已邀约」专家设置；不重复即可修改</span></div><button class="modal-close-btn" type="button" aria-label="关闭">×</button></header>'
   +'<div class="em-upload-body">'
   +'<label>序号<input name="serialCode" maxlength="32" placeholder="如 A2012、E2017（留空保存可清空）"></label>'
   +'<p class="fp-dialog-hint">将同时作为导出 Excel「序号」列及脱敏简历导出文件名（例如 A2012.pdf）。</p>'
   +'<span class="ec-error" role="alert" hidden></span>'
   +'</div>'
   +'<footer class="em-upload-actions">'
   +'<button class="button" type="button" data-serial-clear>清空序号</button>'
   +'<button class="button" type="button" data-serial-cancel>取消</button>'
   +'<button class="button primary" type="submit">保存</button>'
   +'</footer>'
   +'</form>';
  document.body.appendChild(dialog);
  const input=dialog.querySelector('[name="serialCode"]');
  const errEl=dialog.querySelector('.ec-error');
  const submitBtn=dialog.querySelector('button[type="submit"]');
  const clearBtn=dialog.querySelector('[data-serial-clear]');
  const cancelBtn=dialog.querySelector('[data-serial-cancel]');
  const closeBtn=dialog.querySelector('.modal-close-btn');
  input.value=currentCode||'';
  const close=()=>{dialog.close();dialog.remove();};
  const setError=msg=>{errEl.textContent=msg||'';errEl.hidden=!msg;};
  const saveValue=async val=>{
   submitBtn.disabled=true;clearBtn.disabled=true;cancelBtn.disabled=true;
   setError('');
   try{
    const res=await api('/api/experts/serial-numbers',{
     method:'PUT',
     body:JSON.stringify({expertId:session.expertId,serialCode:val})
    });
    const nextCode=res&&res.serialCode?res.serialCode:null;
    if(nextCode)serialCache.set(session.expertId,nextCode);
    else serialCache.delete(session.expertId);
    if(!session.isStale()){
     session.serialCode=nextCode;
     renderDetailSerialBar(session,nextCode);
    }
    for(const row of document.querySelectorAll('#contactList .expert-list-item')){
     if(row.dataset.orcid===session.expertId)applyRowSerialBadge(row,nextCode);
    }
    showStatus(nextCode?`序号已更新为 ${nextCode}`:'序号已清空','ok');
    close();
   }catch(err){
    setError(err.message||'保存失败');
    submitBtn.disabled=false;clearBtn.disabled=false;cancelBtn.disabled=false;
   }
  };
  dialog.querySelector('form').addEventListener('submit',e=>{
   e.preventDefault();
   saveValue(input.value);
  });
  clearBtn.addEventListener('click',()=>saveValue(''));
  cancelBtn.addEventListener('click',close);
  closeBtn.addEventListener('click',close);
  dialog.addEventListener('cancel',e=>{e.preventDefault();close();});
  dialog.showModal();
 }

 const COUNTRY_FALLBACK=[
  {code:'CN',label:'中国',aliases:'china cn'},
  {code:'US',label:'美国',aliases:'usa united states america us'},
  {code:'GB',label:'英国',aliases:'uk united kingdom britain england gb'},
  {code:'DE',label:'德国',aliases:'germany deutschland de'},
  {code:'FR',label:'法国',aliases:'france fr'},
  {code:'IT',label:'意大利',aliases:'italy italia it'},
  {code:'ES',label:'西班牙',aliases:'spain espana es'},
  {code:'NL',label:'荷兰',aliases:'netherlands holland nl'},
  {code:'CH',label:'瑞士',aliases:'switzerland ch'},
  {code:'SE',label:'瑞典',aliases:'sweden se'},
  {code:'AT',label:'奥地利',aliases:'austria at'},
  {code:'BE',label:'比利时',aliases:'belgium be'},
  {code:'PT',label:'葡萄牙',aliases:'portugal pt'},
  {code:'HU',label:'匈牙利',aliases:'hungary hu'},
  {code:'RO',label:'罗马尼亚',aliases:'romania ro'},
  {code:'RS',label:'塞尔维亚',aliases:'serbia rs'},
  {code:'PL',label:'波兰',aliases:'poland pl'},
  {code:'RU',label:'俄罗斯',aliases:'russia ru'},
  {code:'CA',label:'加拿大',aliases:'canada ca'},
  {code:'AU',label:'澳大利亚',aliases:'australia au'},
  {code:'NZ',label:'新西兰',aliases:'new zealand nz'},
  {code:'JP',label:'日本',aliases:'japan jp'},
  {code:'KR',label:'韩国',aliases:'south korea korea kr'},
  {code:'SG',label:'新加坡',aliases:'singapore sg'},
  {code:'MY',label:'马来西亚',aliases:'malaysia my'},
  {code:'ID',label:'印度尼西亚',aliases:'indonesia id'},
  {code:'IN',label:'印度',aliases:'india in'},
  {code:'PK',label:'巴基斯坦',aliases:'pakistan pk'},
  {code:'IL',label:'以色列',aliases:'israel il'},
  {code:'IR',label:'伊朗',aliases:'iran ir'},
  {code:'SA',label:'沙特阿拉伯',aliases:'saudi arabia sa'},
  {code:'AE',label:'阿联酋',aliases:'uae united arab emirates ae'},
  {code:'YE',label:'也门',aliases:'yemen ye'},
  {code:'TR',label:'土耳其',aliases:'turkey turkiye tr'},
  {code:'BR',label:'巴西',aliases:'brazil brasil br'},
  {code:'AR',label:'阿根廷',aliases:'argentina ar'},
  {code:'CL',label:'智利',aliases:'chile cl'},
  {code:'CO',label:'哥伦比亚',aliases:'colombia co'},
  {code:'MX',label:'墨西哥',aliases:'mexico mx'},
  {code:'EG',label:'埃及',aliases:'egypt eg'},
  {code:'NG',label:'尼日利亚',aliases:'nigeria ng'},
  {code:'ZA',label:'南非',aliases:'south africa za'},
  {code:'TN',label:'突尼斯',aliases:'tunisia tn'},
  {code:'MA',label:'摩洛哥',aliases:'morocco ma'},
  {code:'HK',label:'中国香港',aliases:'hong kong hk'},
  {code:'MO',label:'中国澳门',aliases:'macau macao mo'},
  {code:'TW',label:'中国台湾',aliases:'taiwan tw'}
 ];
 const COUNTRY_ALIASES=new Map(COUNTRY_FALLBACK.map(c=>[c.code,c.aliases]));
 const SOURCE_COUNTRY_EXTRAS=[
  {code:'TR',label:'土耳其（伊斯坦布尔亚洲侧）',hint:'亚洲 A',aliases:'turkey turkiye asia anatolia 土耳其 亚洲 亚侧 tr'},
  {code:'TR',label:'土耳其（伊斯坦布尔欧洲侧）',hint:'欧洲 E',aliases:'turkey turkiye europe 土耳其 欧洲 欧侧 tr'}
 ];
 let cachedCountryList=null;
 let countryCatalogPromise=null;

 function loadCountryCatalogOptions(){
  if(cachedCountryList)return Promise.resolve(cachedCountryList);
  if(!countryCatalogPromise){
   countryCatalogPromise=(typeof api==='function'?api('/api/mail/contact-locations/countries'):Promise.reject())
    .then(data=>{
     const rows=Array.isArray(data?.countries)?data.countries:[];
     if(!rows.length){cachedCountryList=COUNTRY_FALLBACK;return cachedCountryList;}
     const seen=new Set();
     const merged=[];
     rows.forEach(c=>{
      const label=String(c?.labelZh||'').trim();
      const code=String(c?.code||'').trim().toUpperCase();
      if(!label||seen.has(label))return;
      seen.add(label);
      const aliases=[code.toLowerCase(),COUNTRY_ALIASES.get(code)||''].filter(Boolean).join(' ');
      merged.push({code,label,aliases});
     });
     COUNTRY_FALLBACK.forEach(fb=>{
      if(!seen.has(fb.label)){seen.add(fb.label);merged.push(fb);}
     });
     cachedCountryList=merged;
     return cachedCountryList;
    })
    .catch(()=>{
     cachedCountryList=COUNTRY_FALLBACK;
     return cachedCountryList;
    });
  }
  return countryCatalogPromise;
 }

 function attachCountrySearchCombobox(input,dialog,fieldName){
  if(!input||input.dataset?.fpCountryBound==='1')return;
  if(input.dataset)input.dataset.fpCountryBound='1';
  input.setAttribute('autocomplete','off');
  if(!input.getAttribute('placeholder')){
   input.setAttribute('placeholder',fieldName==='sourceCountry'?'搜索选择国家（可手动补充备注）':'搜索选择国籍（可手动输入）');
  }
  const wrap=document.createElement('div');
  wrap.className='fp-country-combo';
  const toggleBtn=document.createElement('button');
  toggleBtn.type='button';
  toggleBtn.className='fp-country-toggle';
  toggleBtn.setAttribute('aria-label','展开国家列表');
  toggleBtn.textContent='▾';
  const dropdown=document.createElement('div');
  dropdown.className='fp-country-dropdown';
  dropdown.hidden=true;
  if(input.parentNode&&typeof input.parentNode.insertBefore==='function'){
   input.parentNode.insertBefore(wrap,input);
   wrap.appendChild(input);
   wrap.appendChild(toggleBtn);
   wrap.appendChild(dropdown);
  }else{
   return;
  }

  let activeIdx=-1;
  let currentMatches=[];

  function positionDropdown(){
   if(typeof input.getBoundingClientRect!=='function'||typeof window==='undefined')return;
   const rect=input.getBoundingClientRect();
   if(!rect||rect.width===0)return;
   const vh=window.innerHeight||800;
   const spaceBelow=vh-rect.bottom;
   dropdown.style.position='fixed';
   dropdown.style.left=`${Math.max(8,rect.left)}px`;
   dropdown.style.width=`${Math.max(200,rect.width)}px`;
   if(spaceBelow<220&&rect.top>spaceBelow){
    dropdown.style.top='auto';
    dropdown.style.bottom=`${Math.max(8,vh-rect.top+4)}px`;
   }else{
    dropdown.style.bottom='auto';
    dropdown.style.top=`${rect.bottom+4}px`;
   }
  }

  function closeDropdown(){
   dropdown.hidden=true;
   activeIdx=-1;
  }

  function selectOption(opt){
   if(!opt)return;
   input.value=opt.label;
   input.dispatchEvent(new Event('input',{bubbles:true}));
   closeDropdown();
  }

  function renderOptions(list,rawQuery){
   const q=String(rawQuery||'').trim().toLowerCase();
   const base=fieldName==='sourceCountry'?[...SOURCE_COUNTRY_EXTRAS,...list]:list;
   const matches=q
    ?base.filter(item=>{
     const hay=`${item.label} ${item.code||''} ${item.aliases||''} ${item.hint||''}`.toLowerCase();
     return hay.includes(q);
    })
    :base;
   currentMatches=matches.slice(0,40);
   activeIdx=currentMatches.length?0:-1;
   if(!currentMatches.length){
    dropdown.innerHTML='<div class="fp-country-empty">无预设匹配项，可直接保留当前输入并保存</div>';
   }else{
    dropdown.innerHTML=currentMatches.map((opt,idx)=>
     `<button type="button" class="fp-country-option${idx===activeIdx?' active':''}" data-country-idx="${idx}">`
     +`<span class="fp-country-name">${escapeHtml(opt.label)}</span>`
     +`<span class="fp-country-code">${escapeHtml(opt.hint||opt.code||'')}</span>`
     +'</button>'
    ).join('');
   }
   positionDropdown();
   dropdown.hidden=false;
  }

  function openAndFilter(showAll){
   const q=showAll?'':input.value;
   if(cachedCountryList){
    renderOptions(cachedCountryList,q);
   }else{
    renderOptions(COUNTRY_FALLBACK,q);
    loadCountryCatalogOptions().then(list=>{
     if(!dropdown.hidden)renderOptions(list,showAll?'':input.value);
    });
   }
  }

  input.addEventListener('focus',()=>openAndFilter(false));
  input.addEventListener('input',()=>openAndFilter(false));
  input.addEventListener('keydown',e=>{
   if(dropdown.hidden){
    if(e.key==='ArrowDown'){e.preventDefault();openAndFilter(false);}
    return;
   }
   if(e.key==='ArrowDown'){
    e.preventDefault();
    if(currentMatches.length){
     activeIdx=(activeIdx+1)%currentMatches.length;
     dropdown.querySelectorAll('.fp-country-option').forEach((el,i)=>el.classList.toggle('active',i===activeIdx));
    }
   }else if(e.key==='ArrowUp'){
    e.preventDefault();
    if(currentMatches.length){
     activeIdx=(activeIdx-1+currentMatches.length)%currentMatches.length;
     dropdown.querySelectorAll('.fp-country-option').forEach((el,i)=>el.classList.toggle('active',i===activeIdx));
    }
   }else if(e.key==='Enter'&&activeIdx>=0&&currentMatches[activeIdx]){
    e.preventDefault();
    e.stopPropagation();
    selectOption(currentMatches[activeIdx]);
   }else if(e.key==='Escape'){
    e.preventDefault();
    e.stopPropagation();
    closeDropdown();
   }
  });
  toggleBtn.addEventListener('click',e=>{
   e.preventDefault();
   e.stopPropagation();
   if(!dropdown.hidden){closeDropdown();return;}
   if(typeof input.focus==='function')input.focus();
   openAndFilter(true);
  });
  dropdown.addEventListener('mousedown',e=>{
   e.preventDefault();
  });
  dropdown.addEventListener('click',e=>{
   const btn=e.target.closest('[data-country-idx]');
   if(!btn)return;
   const opt=currentMatches[Number(btn.dataset.countryIdx)];
   selectOption(opt);
  });
  if(dialog){
   dialog.addEventListener('click',e=>{
    if(!dropdown.hidden&&!e.target.closest('.fp-country-combo'))closeDropdown();
   });
   dialog.addEventListener('close',closeDropdown);
  }
 }

 function attachCountrySearchPickers(session){
  const dialog=session?.host?.querySelector('.ec-editor[data-ec-editor="identity"]');
  if(!dialog)return;
  attachCountrySearchCombobox(dialog.querySelector('[name="sourceCountry"]'),dialog,'sourceCountry');
  attachCountrySearchCombobox(dialog.querySelector('[name="nationality"]'),dialog,'nationality');
 }

 const afterExportMountProfile=mountExpertManualProfile;
 mountExpertManualProfile=function(root,context){
  const session=afterExportMountProfile(root,context);
  if(!session)return session;
  attachCountrySearchPickers(session);
  if(session.delegated||!session.expertId)return session;
  const detailScope=root||session.host;
  session.root=detailScope;
  const headerInfo=detailScope?.querySelector('.expert-profile-header .expert-header-info');
  const existingPill=detailScope?.querySelector('[data-role="fp-serial-bar"]');
  if(!existingPill){
   const cachedCode=serialCache.get(String(session.expertId))||null;
   session.serialCode=cachedCode;
   const initiallyEligible=isExpertSerialEligible(session,cachedCode);
   const pill=document.createElement('button');
   pill.type='button';
   pill.className='fp-serial-inline';
   pill.hidden=!initiallyEligible;
   pill.setAttribute('data-role','fp-serial-bar');
   pill.setAttribute('data-serial-edit','');
   pill.title='点击编辑专家序号';
   pill.innerHTML=`<span data-serial-label>${cachedCode?escapeHtml(cachedCode):'序号：未分配'}</span>${SERIAL_EDIT_SVG}`;
   pill.classList.toggle('is-assigned',Boolean(cachedCode));
   pill.addEventListener('click',()=>openSerialEditDialog(session,session.serialCode||null));
   const h2=headerInfo?.querySelector('h2');
   if(headerInfo&&h2){
    let nameRow=headerInfo.querySelector('.fp-name-row');
    if(!nameRow&&h2.parentNode){
     nameRow=document.createElement('div');
     nameRow.className='fp-name-row';
     h2.parentNode.insertBefore(nameRow,h2);
     nameRow.appendChild(h2);
    }
    if(nameRow)nameRow.appendChild(pill);
   }else{
    const profileSec=session.host?.querySelector('.fp-profile');
    if(profileSec){
     const nav=profileSec.querySelector('.ec-nav');
     if(nav)nav.after(pill); else profileSec.prepend(pill);
    }
   }
   const headActionsEl=document.getElementById('contactHeadActions');
   headActionsEl?.addEventListener('change',()=>{
    if(!session.isStale())renderDetailSerialBar(session,session.serialCode||null);
   });
   api('/api/experts/serial-numbers/batch-query',{
    method:'POST',
    body:JSON.stringify({expertIds:[session.expertId]})
   }).then(resp=>{
    if(session.isStale())return;
    const code=(resp&&resp.serialNumbers&&resp.serialNumbers[session.expertId])||null;
    if(code)serialCache.set(String(session.expertId),code);
    session.serialCode=code;
    renderDetailSerialBar(session,code);
   }).catch(()=>{
    if(session.isStale())return;
    renderDetailSerialBar(session,session.serialCode||null);
   });
  }
  mountDetailRoleControl(session,detailScope,headerInfo);
  return session;
 };

 function findCachedExpertRole(session){
  const list=(typeof state==='object'&&Array.isArray(state?.contacts))?state.contacts:[];
  const row=list.find(c=>String(c.orcidId||'')===String(session.expertId||'')||(session.contactId&&String(c.contactId??c.id)===String(session.contactId)));
  if(!row)return {roleCode:null,roleName:null};
  return {roleCode:row.boundRoleCode||null,roleName:row.boundRoleName||row.boundRoleCode||null};
 }

 function populateDetailRoleSelect(select,options,currentCode,currentName){
  if(!select)return;
  const items=Array.isArray(options)?options:[];
  const opts=['<option value="">未绑定</option>'];
  const seen=new Set();
  items.forEach(item=>{
   if(!item||!item.roleCode||seen.has(item.roleCode))return;
   seen.add(item.roleCode);
   opts.push(`<option value="${escapeHtml(item.roleCode)}">${escapeHtml(item.displayName||item.roleCode)}</option>`);
  });
  if(currentCode&&!seen.has(currentCode)){
   opts.push(`<option value="${escapeHtml(currentCode)}">${escapeHtml(currentName||currentCode)}</option>`);
  }
  select.innerHTML=opts.join('');
  select.value=currentCode||'';
 }

 function mountDetailRoleControl(session,detailScope,headerInfo){
  if(!session||!session.expertId||!detailScope)return;
  if(detailScope.querySelector('[data-role="fp-role-bar"]'))return;
  const catalog=typeof window!=='undefined'?window.ExpertRoleCatalog:null;
  const initial=findCachedExpertRole(session);
  session.boundRoleCode=initial.roleCode;
  session.boundRoleName=initial.roleName;
  const canEdit=catalog&&typeof catalog.isAdminEditable==='function'
   ?catalog.isAdminEditable()
   :!(typeof window!=='undefined'&&typeof window.isRestrictedAdminMode==='function'&&window.isRestrictedAdminMode());
  let node;
  if(canEdit){
   node=document.createElement('label');
   node.className='fp-role-inline'+(initial.roleCode?'':' is-unbound');
   node.setAttribute('data-role','fp-role-bar');
   node.innerHTML='<span>角色</span><select class="fp-role-select" data-role="fp-role-select" aria-label="绑定专家角色"><option value="">未绑定</option></select>';
   const select=node.querySelector('[data-role="fp-role-select"]');
   const syncOptions=opts=>{
    if(session.isStale())return;
    populateDetailRoleSelect(select,opts,session.boundRoleCode,session.boundRoleName);
    node.classList.toggle('is-unbound',!session.boundRoleCode);
   };
   syncOptions(catalog&&typeof catalog.getOptions==='function'?catalog.getOptions():[]);
   if(catalog&&typeof catalog.ensureLoaded==='function'){
    catalog.ensureLoaded().then(syncOptions).catch(()=>{});
   }
   select.addEventListener('change',async()=>{
    const prevCode=session.boundRoleCode||'';
    const prevName=session.boundRoleName||null;
    const nextCode=String(select.value||'').trim();
    select.disabled=true;
    try{
     const res=catalog&&typeof catalog.updateBinding==='function'
      ?await catalog.updateBinding(session.expertId,nextCode||null)
      :await api('/api/expert-roles/binding',{method:'PUT',body:JSON.stringify({expertId:session.expertId,roleCode:nextCode||null})});
     if(session.isStale())return;
     session.boundRoleCode=res&&res.roleCode?res.roleCode:null;
     session.boundRoleName=res&&res.roleDisplayName?res.roleDisplayName:session.boundRoleCode;
     node.classList.toggle('is-unbound',!session.boundRoleCode);
     select.value=session.boundRoleCode||'';
     showStatus(session.boundRoleCode?`已绑定角色：${session.boundRoleName||session.boundRoleCode}`:'已解除角色绑定','ok');
    }catch(err){
     if(!session.isStale()){
      session.boundRoleCode=prevCode||null;
      session.boundRoleName=prevName;
      select.value=prevCode;
      node.classList.toggle('is-unbound',!prevCode);
     }
     showStatus((err&&err.message)||'角色绑定更新失败','error');
    }finally{
     if(!session.isStale())select.disabled=false;
    }
   });
  }else{
   node=document.createElement('span');
   node.className='fp-role-readonly'+(initial.roleCode?'':' is-unbound');
   node.setAttribute('data-role','fp-role-bar');
   node.textContent=initial.roleCode?`角色：${initial.roleName||initial.roleCode}`:'角色：未绑定';
  }
  const h2=headerInfo?.querySelector('h2');
  if(headerInfo&&h2){
   let nameRow=headerInfo.querySelector('.fp-name-row');
   if(!nameRow&&h2.parentNode){
    nameRow=document.createElement('div');
    nameRow.className='fp-name-row';
    h2.parentNode.insertBefore(nameRow,h2);
    nameRow.appendChild(h2);
   }
   if(nameRow)nameRow.appendChild(node);
  }else{
   const profileSec=session.host?.querySelector('.fp-profile');
   if(profileSec){
    const nav=profileSec.querySelector('.ec-nav');
    if(nav)nav.after(node);else profileSec.prepend(node);
   }
  }
 }

 async function downloadExportFile(url,payload,fallbackName){
  const prefix=typeof contextPath==='string'?contextPath:'';
  const requestUrl=url.startsWith('/')?`${prefix}${url}`:url;
  const response=await fetch(requestUrl,{
   method:'POST',
   credentials:'same-origin',
   headers:{'Content-Type':'application/json'},
   body:JSON.stringify(payload)
  });
  if(!response.ok){
   let message=`导出失败 (HTTP ${response.status})`;
   const text=await response.text().catch(()=>'');
   if(text){
    try{const data=JSON.parse(text);if(data&&data.message)message=data.message;}catch(_e){message=text;}
   }
   throw new Error(message);
  }
  const cd=response.headers.get('Content-Disposition')||'';
  let fileName=fallbackName;
  const utfMatch=cd.match(/filename\*=UTF-8''([^;]+)/i);
  if(utfMatch)fileName=decodeURIComponent(utfMatch[1]);
  else{
   const plainMatch=cd.match(/filename="?([^";]+)"?/i);
   if(plainMatch)fileName=plainMatch[1];
  }
  const blob=await response.blob();
  const objectUrl=URL.createObjectURL(blob);
  const link=document.createElement('a');
  link.href=objectUrl;
  link.download=fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(objectUrl);
 }

 function jumpToExpertFromExport(item){
  const listRow=[...document.querySelectorAll('#contactList .expert-list-item')].find(r=>r.dataset.orcid===item.expertId);
  if(listRow){listRow.click();return;}
  if(item.contactId){
   state.selectedExpertOrcid=item.expertId;
   loadContactDetail(item.contactId,beginContactDetailPresentation()).catch(err=>showStatus(err.message,'error'));
   return;
  }
  showExpertDetail({orcidId:item.expertId,displayName:item.displayName,indexLevel:item.indexLevel||'APPLICATION'},beginContactDetailPresentation());
 }

 function openExportPreflightDialog(mode,preflight,expertIds){
  const isExcel=mode==='excel';
  const missing=isExcel?(preflight.missingSerialExperts||[]):(preflight.skippedExperts||[]);
  const readyCount=isExcel?(Number(preflight.existingSerialCount||0)+Number(preflight.willAutoAssignCount||0)):Number(preflight.readyExpertCount||0);
  const dialog=document.createElement('dialog');
  dialog.className='em-upload-dialog fp-export-dialog';
  dialog.setAttribute('aria-label',isExcel?'导出 Excel 确认':'导出脱敏简历确认');
  const rowsHtml=missing.map((item,idx)=>
   `<div class="fp-export-missing-row" data-missing-idx="${idx}">`
   +'<div class="fp-export-missing-main">'
   +`<strong>${escapeHtml(item.displayName||item.expertId)}</strong>`
   +`<small>${escapeHtml(item.expertId)}</small>`
   +'</div>'
   +`<span class="fp-export-missing-reason">${escapeHtml(item.reason)}</span>`
   +'<button type="button" class="button small" data-missing-jump>去查看</button>'
   +'</div>'
  ).join('');
  dialog.innerHTML=
   '<form>'
   +`<header class="em-upload-head"><div class="em-upload-title"><h3>${isExcel?'导出 Excel 前置检查':'导出脱敏简历前置检查'}</h3>`
   +`<span class="em-upload-subtitle">已选 ${preflight.totalSelected} 人，可导出 ${readyCount} 人，以下 ${missing.length} 人信息缺失：</span></div>`
   +'<button class="modal-close-btn" type="button" aria-label="关闭">×</button></header>'
   +'<div class="em-upload-body">'
   +`<div class="fp-export-missing-list">${rowsHtml}</div>`
   +'<span class="ec-error" role="alert" hidden></span>'
   +'</div>'
   +'<footer class="em-upload-actions">'
   +'<button class="button" type="button" data-export-cancel>先去补全</button>'
   +`<button class="button primary" type="submit" ${readyCount===0?'disabled':''}>${isExcel?'忽略未有序号专家，继续导出':'忽略未就绪专家，继续导出'}</button>`
   +'</footer>'
   +'</form>';
  document.body.appendChild(dialog);
  const close=()=>{dialog.close();dialog.remove();};
  const errEl=dialog.querySelector('.ec-error');
  const submitBtn=dialog.querySelector('button[type="submit"]');
  dialog.querySelectorAll('[data-missing-jump]').forEach(btn=>{
   btn.addEventListener('click',()=>{
    const row=btn.closest('[data-missing-idx]');
    const item=missing[Number(row.dataset.missingIdx)];
    close();
    if(item)jumpToExpertFromExport(item);
   });
  });
  dialog.querySelector('[data-export-cancel]').addEventListener('click',close);
  dialog.querySelector('.modal-close-btn').addEventListener('click',close);
  dialog.addEventListener('cancel',e=>{e.preventDefault();close();});
  dialog.querySelector('form').addEventListener('submit',async e=>{
   e.preventDefault();
   submitBtn.disabled=true;
   errEl.hidden=true;
   try{
    await performExportDownload(mode,expertIds,true);
    close();
   }catch(err){
    errEl.textContent=err.message||'导出失败';
    errEl.hidden=false;
    submitBtn.disabled=readyCount===0;
   }
  });
  dialog.showModal();
 }

 async function performExportDownload(mode,expertIds,ignore){
  if(mode==='excel'){
   await downloadExportFile('/api/experts/export/excel',{expertIds,ignoreMissingSerial:ignore},'专家总表.xlsx');
   showStatus('专家总表 Excel 已导出','ok');
  }else{
   await downloadExportFile('/api/experts/export/desensitized-cv',{expertIds,ignoreIncomplete:ignore},'脱敏简历.zip');
   showStatus('脱敏简历压缩包已导出','ok');
  }
  refreshListSerialBadges();
 }

 async function startBatchExport(mode){
  if(selectedExperts.size===0){
   showStatus('请先勾选要导出的专家','warn');
   return;
  }
  const expertIds=Array.from(selectedExperts.keys());
  const btn=document.getElementById(mode==='excel'?'fpExportExcelBtn':'fpExportCvBtn');
  const prevText=btn?btn.textContent:'';
  if(btn){btn.disabled=true;btn.textContent='检查中…';}
  try{
   const preflightUrl=mode==='excel'?'/api/experts/export/excel/preflight':'/api/experts/export/desensitized-cv/preflight';
   const preflight=await api(preflightUrl,{method:'POST',body:JSON.stringify({expertIds})});
   const missing=mode==='excel'?(preflight.missingSerialExperts||[]):(preflight.skippedExperts||[]);
   if(missing.length>0){
    openExportPreflightDialog(mode,preflight,expertIds);
    return;
   }
   await performExportDownload(mode,expertIds,false);
  }finally{
   if(btn){btn.disabled=false;if(prevText)btn.textContent=prevText;}
  }
 }

 ensureExportBar();

 // 桌面三态左右横拉布局：默认全宽仅列表 ⇄ 展开右侧详情 ⇄ 左右分栏（支持拖拽中缝横拉调宽）。
 const ICON_TO_SPLIT='<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2"/><line x1="9" y1="4" x2="9" y2="20"/></svg>';
 const ICON_TO_SINGLE='<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2"/><line x1="9" y1="4" x2="9" y2="20"/><polyline points="15 9 12 12 15 15"/></svg>';
 let contactsPaneToggleBtn=null;
 let detailHideTimer=null;

 function getContactsLayoutEl(){
  return document.querySelector('#view-contacts .contacts-layout')||document.querySelector('.contacts-layout');
 }

 function syncSplitLeftVar(layout,explicitPx){
  if(!layout||!layout.style||typeof layout.style.setProperty!=='function')return;
  let width=Number(explicitPx);
  if(!Number.isFinite(width)||width<=0){
   const cols=String(layout.style.gridTemplateColumns||'');
   const m=cols.match(/^(\d+(?:\.\d+)?)px/);
   if(m)width=Number(m[1]);
  }
  if(!Number.isFinite(width)||width<=0){
   const saved=typeof localStorage!=='undefined'?Number(localStorage.getItem('contacts-list-width')):NaN;
   width=Number.isFinite(saved)&&saved>=200?saved:500;
  }
  layout.style.setProperty('--fp-split-left',`${Math.round(width)}px`);
 }

 function syncContactsPaneIcon(){
  const layout=getContactsLayoutEl();
  const btn=contactsPaneToggleBtn||document.getElementById('toggleContactsListBtn');
  if(!layout||!btn)return;
  const collapsed=layout.classList.contains('is-list-collapsed');
  btn.classList.add('fp-layout-icon-btn');
  btn.innerHTML=collapsed?ICON_TO_SPLIT:ICON_TO_SINGLE;
  btn.title=collapsed?'切换为分栏展示（向右拉出左侧列表）':'仅展示右侧详情（向左收起列表）';
  btn.setAttribute('aria-label',collapsed?'切换为分栏展示':'仅展示右侧详情');
  btn.setAttribute('aria-expanded',String(!collapsed));
 }

 function enterContactsListOnlyMode(){
  const layout=getContactsLayoutEl();
  if(!layout)return;
  if(typeof unmountExpertManualProfilePanels==='function')unmountExpertManualProfilePanels();
  layout.classList.add('is-detail-hidden');
  layout.classList.remove('is-list-collapsed');
  if(typeof state==='object'&&state)state.selectedExpertOrcid=null;
  document.querySelectorAll('#contactList .list-item.active').forEach(el=>el.classList.remove('active'));
  if(detailHideTimer&&typeof clearTimeout==='function')clearTimeout(detailHideTimer);
  const hideHead=()=>{
   if(layout.classList.contains('is-detail-hidden')){
    const headActions=document.getElementById('contactHeadActions');
    if(headActions)headActions.hidden=true;
   }
  };
  if(typeof setTimeout==='function')detailHideTimer=setTimeout(hideHead,580);
  else hideHead();
  syncContactsPaneIcon();
 }

 function enterContactsDetailMode(){
  const layout=getContactsLayoutEl();
  if(!layout)return;
  if(detailHideTimer&&typeof clearTimeout==='function'){
   clearTimeout(detailHideTimer);
   detailHideTimer=null;
  }
  if(layout.classList.contains('is-detail-hidden')){
   layout.classList.remove('is-detail-hidden');
   layout.classList.add('is-list-collapsed');
  }
  syncContactsPaneIcon();
 }

 function setupContactsPaneToggle(){
  const layout=getContactsLayoutEl();
  if(layout)syncSplitLeftVar(layout);
  const rawBtn=document.getElementById('toggleContactsListBtn');
  if(rawBtn){
   const btn=typeof rawBtn.cloneNode==='function'&&typeof rawBtn.replaceWith==='function'?rawBtn.cloneNode(false):rawBtn;
   if(btn!==rawBtn)rawBtn.replaceWith(btn);
   contactsPaneToggleBtn=btn;
   if(!document.getElementById('fpDetailBackBtn')&&btn.parentNode&&typeof btn.parentNode.insertBefore==='function'){
    const backBtn=document.createElement('button');
    backBtn.type='button';
    backBtn.id='fpDetailBackBtn';
    backBtn.className='button small fp-detail-back-btn';
    backBtn.textContent='‹ 返回列表';
    backBtn.title='返回全宽专家列表';
    backBtn.addEventListener('click',()=>enterContactsListOnlyMode());
    btn.parentNode.insertBefore(backBtn,btn);
   }
   btn.addEventListener('click',()=>{
    if(typeof window!=='undefined'&&window.innerWidth<=1024)return;
    const cur=getContactsLayoutEl();
    if(!cur)return;
    syncSplitLeftVar(cur);
    cur.classList.remove('is-detail-hidden');
    cur.classList.toggle('is-list-collapsed');
    syncContactsPaneIcon();
   });
  }
  const resizer=document.getElementById('contactsLayoutResizer');
  if(resizer&&layout&&resizer.dataset?.fpSlideBound!=='1'){
   if(resizer.dataset)resizer.dataset.fpSlideBound='1';
   resizer.addEventListener('pointerdown',()=>{
    if(typeof window!=='undefined'&&window.innerWidth<=1024)return;
    layout.classList.add('is-resizing');
   });
   resizer.addEventListener('pointermove',e=>{
    if(!layout.classList.contains('is-resizing'))return;
    syncSplitLeftVar(layout);
    if(e&&typeof e.clientX==='number'&&typeof layout.getBoundingClientRect==='function'){
     const rect=layout.getBoundingClientRect();
     if(rect&&rect.width>0){
      const maxW=Math.min(800,(typeof window!=='undefined'&&window.innerWidth?window.innerWidth:1440)*0.6);
      const clamped=Math.max(200,Math.min(maxW,e.clientX-rect.left));
      syncSplitLeftVar(layout,clamped);
     }
    }
   });
   const stopResize=()=>{layout.classList.remove('is-resizing');syncSplitLeftVar(layout);};
   resizer.addEventListener('pointerup',stopResize);
   resizer.addEventListener('pointercancel',stopResize);
   resizer.addEventListener('dblclick',()=>syncSplitLeftVar(layout,500));
  }
  ['btnLayoutDefault','btnLayoutWideList','btnLayoutSplit'].forEach(id=>{
   document.getElementById(id)?.addEventListener('click',()=>{if(layout)syncSplitLeftVar(layout);});
  });
  if(layout&&!(typeof state==='object'&&state&&state.selectedExpertOrcid)){
   layout.classList.add('is-booting');
   layout.classList.add('is-detail-hidden');
   layout.classList.remove('is-list-collapsed');
   const clearBoot=()=>layout.classList.remove('is-booting');
   if(typeof requestAnimationFrame==='function')requestAnimationFrame(()=>requestAnimationFrame(clearBoot));
   else if(typeof setTimeout==='function')setTimeout(clearBoot,0);
   else clearBoot();
  }
  syncContactsPaneIcon();
 }

 if(typeof initLayoutResizer==='function'){
  const nativeInitLayoutResizer=initLayoutResizer;
  initLayoutResizer=function(){
   nativeInitLayoutResizer();
   setupContactsPaneToggle();
  };
 }else{
  setupContactsPaneToggle();
 }

 if(typeof beginContactDetailPresentation==='function'){
  const nativeBeginDetail=beginContactDetailPresentation;
  beginContactDetailPresentation=function(...args){
   enterContactsDetailMode();
   return nativeBeginDetail.apply(this,args);
  };
 }

 if(typeof scrollBackToContactsList==='function'){
  const nativeScrollBack=scrollBackToContactsList;
  scrollBackToContactsList=function(){
   if(typeof isMobileCoreViewport==='function'&&isMobileCoreViewport()){
    return nativeScrollBack();
   }
   enterContactsListOnlyMode();
  };
 }
}
