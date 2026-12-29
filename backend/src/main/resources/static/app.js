const $ = id => document.getElementById(id)
const states = {QUEUED:'等待', RUNNING:'执行中', RECONCILING:'待核对', SUCCEEDED:'已完成'}
const steps = ['前往 A','装货','前往 B','卸货']
const time = date => new Date(date).toLocaleTimeString('zh-CN',{hour12:false})
let data, selected, busy = false, stale = true, generation = 0
const alertBox = document.querySelector('[role=alert]')
function notice(message) {
  alertBox.hidden = !message
  alertBox.textContent = message
}
function lock() {
  document.querySelectorAll('[data-op]').forEach(b => b.disabled = busy || stale)
}
function render(s) {
  if (s.run !== data?.run) selected = null
  const changed = s.run !== data?.run || s.version !== data?.version
  data = s
  stale = false
  $('sync').textContent = '更新于 ' + time(Date.now())
  for (const r of s.robots) {
    const p = r.report
    const track = $(r.id)
    if (!track.children.length) track.innerHTML = '<em></em><b></b>'
    const marker = track.lastElementChild
    let x = {P1:0,P2:0,A:50,B:100}[p.position]
    if (p.running?.action === 'A1') x += (50-x)*p.elapsed/6
    if (p.running?.action === 'A3') x += 50*p.elapsed/8
    marker.style.left = x+'%'
    marker.className = r.online ? '' : 'off'
    marker.textContent = r.id + (p.loaded ? ' ▣' : '')
  }
  if (changed) {
    $('pause').dataset.op = s.paused ? 'resume' : 'pause'
    $('pause').textContent = s.paused ? '恢复新派单' : '暂停新派单'
    $('metrics').innerHTML = [['在线',s.robots.filter(r=>r.online).length+'/2'],
      ...Object.entries(states).map(([key,name])=>[name,s.tasks.filter(t=>t.state===key).length])]
      .map(([name,n])=>'<div>'+name+'<b>'+n+'</b></div>').join('')
    $('run').textContent = '运行编号 '+s.run.slice(0,8)
    $('cars').innerHTML = s.robots.map(r=>{
      const button = (op,label,active=false)=>`<button class="${active?'active':''}" data-robot="${r.id}" data-op="${op}">${label}</button>`
      return `<div class="car"><b>${r.id}</b><span class="${r.online?'good':'warn'}">${r.online?'● 在线':'● 离线'}</span>
      <span>电量 ${r.battery}%</span><span>${r.report.position} · ${r.motion}</span>
      <span>${r.report.loaded?'载货':'空载'}</span><strong>${r.occupancy} ${r.task||''}</strong></div>
      <div class="controls">${r.online?button('offline','模拟断联'):button('online','恢复连接')}
      ${r.online && r.occupancy==='核对中'?button('online','重新核对'):''}
      ${!r.online && r.task?button('conflict','重连并模拟载荷冲突'):''}
      ${button(r.cutAfterLoad?'disarm':'arm',r.cutAfterLoad?'✓ 下次装货后断联':'下次装货后断联',r.cutAfterLoad)}</div>`
    }).join('')
    details()
  }
  lock()
}
function details() {
  $('orders').innerHTML = data.tasks.map(t=>`<button class="ticket ${selected===t.id?'active':''}" data-task="${t.id}">
    <span class="${t.reason?'warn':'good'}">${states[t.state]}</span><b>${t.id}</b>　${t.robot||'未分车'}
    <small>${t.reason || (t.current ? t.current.id+' · '+steps[t.completed] : t.completed===4?'卸货已确认':'等待下一动作')}</small>
    <div class="progress">${steps.map((step,i)=>`<div class="${i<t.completed?'done':i===t.completed&&t.current?'now':''}">${step}</div>`).join('')}</div>
  </button>`).join('') || '<div class="empty">暂无任务<br>提交 A → B 取送单即可开始调度</div>'
  $('selected').textContent = selected||''
  $('events').innerHTML = data.events.filter(e=>!selected||e.task===selected).reverse().map(e=>
    `<div class="row"><small>${time(e.time)}</small><b>${e.task||'系统'}</b> ${e.robot||''}
    <code>${[e.assignment,e.action,e.command].filter(Boolean).join(' / ')}</code>${e.message}</div>`).join('')
}
async function poll() {
  if (busy) return
  const token = ++generation
  try {
    const res = await fetch('/api/v1/snapshot',{signal:AbortSignal.timeout(3000)})
    if (!res.ok) throw Error()
    const s = await res.json()
    if (token === generation) {
      if (stale) notice('')
      render(s)
    }
  } catch {
    if (token !== generation) return
    stale = true
    $('sync').textContent = '快照已过期'
    notice('服务连接中断，正在重试')
    lock()
  }
}
document.addEventListener('click',async e=>{
  const b = e.target.closest('button')
  if (!b || !data) return
  if (b.id==='all'||b.dataset.task) {
    selected = b.dataset.task
    details()
    $('events').scrollTop = 0
    return
  }
  if (b.id==='export') {
    const a = document.createElement('a')
    a.href = URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}))
    a.download = 'fleet-'+data.run+'.json'
    a.click()
    setTimeout(()=>URL.revokeObjectURL(a.href),1000)
    return
  }
  const {op,robot} = b.dataset
  if (!op || busy || stale || (op==='reset'&&!confirm('清空本次模拟任务和事件？'))) return
  busy = true
  generation++
  lock()
  notice('')
  try {
    const res = await fetch('/api/v1/'+(op==='create'?'tasks':'simulation/runs'),{
      method:'POST',headers:{'Content-Type':'application/json'},signal:AbortSignal.timeout(5000),
      body:JSON.stringify({operation:op,robot,run:data.run,version:data.version,requestId:crypto.randomUUID()})
    })
    if (!res.ok) throw Error(res.status===409?'进度已更新，请核对后重试':'操作失败，请检查当前场景')
    const s = await res.json()
    if (op==='create') selected = s.tasks.at(-1).id
    render(s)
  } catch(err) {
    notice(err.name==='Error'?err.message:'请求结果未知，请核对事件')
    setTimeout(()=>{if(!stale) notice('')},4000)
  } finally {
    busy = false
    lock()
    poll()
  }
})
poll()
setInterval(poll,600)