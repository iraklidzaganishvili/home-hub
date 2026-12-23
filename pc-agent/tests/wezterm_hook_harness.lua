-- Behaviour tests for src/cbox/wezterm-hook.lua, run by tests/wezterm_hook.rs with a Lua 5.3+
-- interpreter: `lua wezterm_hook_harness.lua <hook.lua> <empty tmp dir>`. Prints "ok <name>" or
-- "FAIL <name>: <why>" per case, then "<n> passed, <m> failed"; exits 1 on any failure.
--
-- The fake `wezterm` copies what the user's WezTerm 20261010-083911-e2a98e1b does where the 1.8.0 hook
-- went wrong or could go wrong, so the fake is as lossy as the real thing:
--   * the user's GUI is a client of their mux. A tab-title change on either side is sent to the other side
--     with the changed value, and applying a different value there sends it back again; nothing
--     debounces it (wezterm-client/src/domain.rs mux_notify_client_domain TabTitleChanged,
--     client.rs process_unilateral TabTitleChanged, wezterm-mux-server-impl dispatch.rs).
--   * after a spawn the GUI resyncs (ListPanes) and applies the mux's titles of that moment, which
--     can be older than a title the GUI set meanwhile.
--   * window workspaces, by contrast, are sent as the window's current value on both sides.
--   * ClientDomain::spawn creates the new window in the mux under the GUI's active workspace.
--   * a spawn into a detached domain attaches it first (mux/src/lib.rs spawn_tab_or_window), and the
--     first connect of their `unix` domain runs its serve_command (schtasks WezTermMux) when their mux is
--     down (wezterm-client client.rs unix_connect): that starts a WezTerm server. A spawn without a
--     domain goes to the default domain; SwitchToWorkspace into an empty workspace spawns a default tab
--     (termwindow/mod.rs SwitchToWorkspace).
--   * every wezterm.time.call_after keeps its callback in the Lua registry for good (config/src/lua.rs
--     wrap_callback -> register_event); a callback runs as a coroutine, where wezterm.sleep_ms yields.
--     A callback whose config generation is no longer current when its timer fires is skipped
--     (lua-api-crates/time-funcs ScheduledEvent::run); one already running is not stopped.
if _VERSION < 'Lua 5.3' then print('skip ' .. _VERSION) os.exit(0) end
local HOOK, TMP = arg[1], arg[2]
assert(HOOK and TMP, 'usage: lua wezterm_hook_harness.lua <hook.lua> <tmp dir>')

local SESSION = 'bddccb48-7d52-49e4-a068-0a1dfb2e439a'
local VIEWER = string.rep('ab', 8)
local TICKET = VIEWER .. '.' .. string.rep('cd', 32)
local VIEWER2 = string.rep('ef', 8)
local TICKET2 = VIEWER2 .. '.' .. string.rep('cd', 32)
local LIMIT = 20000 -- mux messages; a settled exchange needs a handful

local real_getenv, real_time = os.getenv, os.time

-- ------------------------------------------------------------------ tiny JSON (flat objects)
local function json_encode(t)
  local keys = {}
  for k in pairs(t) do keys[#keys + 1] = k end
  table.sort(keys)
  local parts = {}
  for _, k in ipairs(keys) do
    local v = t[k]
    local s = type(v) == 'string' and string.format('%q', v) or tostring(v)
    parts[#parts + 1] = string.format('"%s":%s', k, s)
  end
  return '{' .. table.concat(parts, ',') .. '}'
end

local function json_decode(s)
  assert(s:match('^%s*{.*}%s*$'), 'not an object')
  local t = {}
  for k, v in s:gmatch('"([%w_]+)"%s*:%s*"([^"]*)"') do t[k] = v end
  for k, v in s:gmatch('"([%w_]+)"%s*:%s*([%w%.%-]+)') do
    if v == 'true' then t[k] = true elseif v == 'false' then t[k] = false else t[k] = tonumber(v) end
  end
  return t
end

-- ------------------------------------------------------------------ the fake world
local case_no = 0

local function new_world(opts)
  opts = opts or {}
  case_no = case_no + 1
  local w = {
    now = opts.now or 100,
    timers = {},
    entries = {},
    G = opts.G or {},
    active_ws = opts.active_ws or 'default',
    gui_ready = opts.gui_ready ~= false,
    to_server = {}, to_client = {},
    pending_ws = {},
    next_id = 40,
    windows = {}, -- local (GUI) mirrors, in creation order
    stats = { focus = 0, mux_set_active = 0, switches = 0, actions = {}, title_msgs = 0,
              tab_bar_redraws = 0, spawns = {}, ws_sets = 0, activates = 0, errors = {},
              call_afters = 0, server_starts = 0, default_spawns = 0 },
    spawn_error = opts.spawn_error,
    domain = opts.domain or 'Attached', -- 'Attached', 'Detached' or 'missing'
  }
  w.base = TMP .. '/c' .. case_no
  w.dir = w.base .. '\\home-hub\\wez-requests'

  local server = { windows = {}, tabs = {} }
  w.server = server
  local tabs, panes = {}, {}
  w.tabs = tabs

  -- GUI side tab title change: tab bar redraw, and the change goes to the mux with its value.
  local function client_set_title(id, title)
    local tab = tabs[id]
    if tab.title == title then return end
    tab.title = title
    w.stats.tab_bar_redraws = w.stats.tab_bar_redraws + 1
    w.stats.title_msgs = w.stats.title_msgs + 1
    table.insert(w.to_server, { op = 'set_title', tab = id, title = title })
  end
  w.client_set_title = client_set_title

  local window_obj, tab_obj, pane_obj
  function tab_obj(id)
    return {
      tab_id = function() return id end,
      set_title = function(_, t) client_set_title(id, t) end,
      get_title = function() return tabs[id].title end,
      activate = function() w.stats.activates = w.stats.activates + 1 end,
      window = function() return window_obj(tabs[id].window) end,
    }
  end
  function pane_obj(id)
    return { pane_id = function() return id end, tab = function() return tab_obj(panes[id].tab) end }
  end

  -- Domain resolution as in Mux::spawn_tab_or_window: no domain -> the default one; a detached
  -- domain is attached first, and their unix domain's first connect starts their mux (serve_command).
  local function resolve_domain(spec)
    local name = spec.domain and spec.domain.DomainName
    if not name then
      w.stats.default_spawns = w.stats.default_spawns + 1
      return
    end
    if name ~= 'unix' or w.domain == 'missing' then error('domain name "' .. name .. '" is invalid') end
    if w.domain == 'Detached' then
      w.stats.server_starts = w.stats.server_starts + 1
      w.domain = 'Attached'
    end
  end

  local function spawn_into(win_id, spec)
    if w.spawn_error then error(w.spawn_error) end
    resolve_domain(spec)
    w.next_id = w.next_id + 1
    local id = w.next_id
    server.tabs[id] = { title = '', window = win_id }
    tabs[id] = { title = '', window = win_id }
    panes[id] = { tab = id }
    table.insert(w.stats.spawns, spec)
    -- The mux announces the new tab; the GUI resyncs and asks for the pane list right away.
    table.insert(w.to_server, { op = 'list_panes' })
    return tab_obj(id), pane_obj(id)
  end

  function window_obj(id)
    local win = w.windows[id]
    return {
      window_id = function() return id end,
      get_workspace = function() return win.ws end,
      set_workspace = function(_, ws)
        w.stats.ws_sets = w.stats.ws_sets + 1
        if win.ws ~= ws then win.ws = ws; w.pending_ws[id] = true end
      end,
      spawn_tab = function(_, spec) return spawn_into(id, spec) end,
    }
  end

  local function new_window(local_ws)
    w.next_id = w.next_id + 1
    local id = w.next_id
    w.windows[id] = { ws = local_ws }
    w.windows[#w.windows + 1] = id
    server.windows[id] = { ws = w.active_ws }
    return id
  end
  w.new_window = new_window

  local gui = {
    active_workspace = function() return w.active_ws end,
    active_pane = function() return { pane_id = function() return 1 end } end,
    -- MuxTab:get_size() of the tab his window shows; opts.tab_size = false: no active tab.
    active_tab = function()
      if opts.tab_size == false then error('no active tab') end
      local size = opts.tab_size or { cols = 211, rows = 49 }
      return { get_size = function() return { cols = size.cols, rows = size.rows, pixel_width = 1688, pixel_height = 980, dpi = 96 } end }
    end,
    focus = function() w.stats.focus = w.stats.focus + 1 end,
    perform_action = function(_, action, pane)
      assert(type(pane) == 'table' and pane.pane_id, 'perform_action needs a pane')
      table.insert(w.stats.actions, action)
      if action.SwitchToWorkspace then
        w.stats.switches = w.stats.switches + 1
        local name = action.SwitchToWorkspace.name
        local found = false
        for _, id in ipairs(w.windows) do found = found or w.windows[id].ws == name end
        if not found then
          -- an empty workspace gets a new window with the default program in the default domain
          w.stats.default_spawns = w.stats.default_spawns + 1
          if w.domain == 'Detached' then w.stats.server_starts = w.stats.server_starts + 1 end
        end
        w.active_ws = name
      end
    end,
  }

  w.wezterm = {
    gui = { gui_windows = function() return w.gui_ready and { gui } or {} end },
    GLOBAL = w.G,
    action = setmetatable({}, { __index = function(_, k) return function(a) return { [k] = a } end end }),
    time = { call_after = function(d, f)
      w.stats.call_afters = w.stats.call_afters + 1
      table.insert(w.timers, { at = w.now + d, co = coroutine.create(f), gen = w.generation })
    end },
    sleep_ms = function(ms)
      assert(coroutine.isyieldable(), 'wezterm.sleep_ms outside an event or call_after callback')
      coroutine.yield(ms)
    end,
    json_parse = json_decode,
    json_encode = json_encode,
    read_dir = function()
      local out = {}
      for _, p in ipairs(w.entries) do
        local f = io.open(p, 'rb')
        if f then f:close(); out[#out + 1] = p end
      end
      return out
    end,
    log_error = function(m) table.insert(w.stats.errors, m) end,
    log_warn = function() end,
    mux = {
      get_pane = function(id) return panes[id] and pane_obj(id) or nil end,
      get_domain = function(n)
        if n ~= 'unix' or w.domain == 'missing' then return nil end
        return { state = function() return w.domain end }
      end,
      all_windows = function()
        local out = {}
        for _, id in ipairs(w.windows) do out[#out + 1] = window_obj(id) end
        return out
      end,
      set_active_workspace = function(ws) w.stats.mux_set_active = w.stats.mux_set_active + 1; w.active_ws = ws end,
      -- His mux's workspaces: the active one, every window's, and opts.workspaces (background ones).
      get_workspace_names = function()
        local seen, out = {}, {}
        local function add(ws) if ws and not seen[ws] then seen[ws] = true; out[#out + 1] = ws end end
        add(w.active_ws)
        for _, id in ipairs(w.windows) do add(w.windows[id].ws) end
        for _, ws in ipairs(opts.workspaces or {}) do add(ws) end
        return out
      end,
      spawn_window = function(spec)
        -- opts.sized_spawn_error: WezTerm rejects a width/height (raised before any window exists).
        if opts.sized_spawn_error and (spec.width or spec.height) then error(opts.sized_spawn_error) end
        local id = new_window(spec.workspace or w.active_ws)
        local tab, pane = spawn_into(id, spec)
        return tab, pane, window_obj(id)
      end,
    },
  }
  return w
end

-- One mux message each way per round until both queues are empty. Returns the messages delivered.
local function pump(w, limit)
  local delivered = 0
  local function flush_ws()
    for id in pairs(w.pending_ws) do
      table.insert(w.to_server, { op = 'set_ws', win = id, ws = w.windows[id].ws })
    end
    w.pending_ws = {}
  end
  flush_ws()
  while (#w.to_server > 0 or #w.to_client > 0) and delivered < limit do
    local m = table.remove(w.to_server, 1)
    if m then
      delivered = delivered + 1
      if m.op == 'list_panes' then
        local titles = {}
        for id, t in pairs(w.server.tabs) do titles[id] = t.title end
        table.insert(w.to_client, { op = 'list_panes', titles = titles })
      elseif m.op == 'set_title' then
        local t = w.server.tabs[m.tab]
        if t and t.title ~= m.title then
          t.title = m.title
          table.insert(w.to_client, { op = 'title', tab = m.tab, title = m.title })
        end
      elseif m.op == 'set_ws' then
        local sw = w.server.windows[m.win]
        if sw.ws ~= m.ws then
          sw.ws = m.ws
          table.insert(w.to_client, { op = 'ws', win = m.win })
        end
      end
    end
    local c = table.remove(w.to_client, 1)
    if c then
      delivered = delivered + 1
      if c.op == 'list_panes' then
        for id, title in pairs(c.titles) do w.client_set_title(id, title) end
      elseif c.op == 'title' then
        w.client_set_title(c.tab, c.title)
      elseif c.op == 'ws' then
        local cur = w.server.windows[c.win].ws -- the mux sends the window's current workspace
        if w.windows[c.win].ws ~= cur then w.windows[c.win].ws = cur; w.pending_ws[c.win] = true end
      end
    end
    flush_ws()
  end
  return delivered
end

-- Fire due timers in order (each may schedule more), pumping the mux between them.
local function run_until(w, t)
  while true do
    local best
    for i, tm in ipairs(w.timers) do
      if tm.at <= t and (not best or tm.at < w.timers[best].at) then best = i end
    end
    if not best then break end
    local tm = table.remove(w.timers, best)
    w.now = tm.at
    if tm.started or tm.gen == w.generation then
      local ok, ms = coroutine.resume(tm.co)
      if not ok then
        table.insert(w.stats.errors, 'callback: ' .. tostring(ms)) -- WezTerm logs it; that loop is over
      elseif coroutine.status(tm.co) == 'suspended' then
        table.insert(w.timers, { at = w.now + ms / 1000, co = tm.co, started = true })
      end
    end
    w.delivered = (w.delivered or 0) + pump(w, LIMIT)
  end
  w.now = t
end

-- WezTerm evaluates the config (with the hook) again: a new config generation.
local function load_hook(w)
  w.generation = (w.generation or 0) + 1
  os.getenv = function(k)
    if k == 'LOCALAPPDATA' then return w.base end
    if k == 'SystemRoot' then return 'C:\\Windows' end
    if k == 'USERPROFILE' then return 'C:\\Users\\user' end
    return real_getenv(k)
  end
  os.time = function(t) if t then return real_time(t) end return math.floor(w.now) end
  package.loaded.wezterm = w.wezterm
  assert(loadfile(HOOK))()
end

local function read(path)
  local f = io.open(path, 'rb')
  if not f then return nil end
  local s = f:read('a'); f:close()
  return s
end

local function drop(w, id, body)
  local path = w.dir .. '\\' .. id .. '.json'
  local f = assert(io.open(path, 'wb')); f:write(body); f:close()
  table.insert(w.entries, path)
  return path
end

local function result(w, id)
  local s = read(w.dir .. '\\' .. id .. '.result')
  return s and json_decode(s)
end

-- Drop a request and let the hook's poll find it (a tick is due every 0.5 s).
local function ask(w, id, body)
  local path = drop(w, id, body)
  run_until(w, w.now + 0.6)
  return result(w, id), read(path) ~= nil
end

local function show_req(opts)
  opts = opts or {}
  return string.format('{"v":1,"kind":"show","session":"%s","ticket":"%s","title":"Pie charts","live":"%s"%s}',
    opts.session or SESSION, opts.ticket or TICKET, opts.live or '', opts.extra or '')
end

-- A started world: hook loaded long ago in a running GUI.
local function started(opts)
  local w = new_world(opts)
  load_hook(w)
  run_until(w, w.now + 5)
  return w
end

-- ------------------------------------------------------------------ cases
local cases = {}
local function case(name, f) cases[#cases + 1] = { name = name, f = f } end

case('first_tap_opens_a_tab_in_claude_box_with_the_fixed_command', function()
  local w = started()
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok == true and r.reused == false, 'answer: ' .. tostring(r and json_encode(r)))
  assert(#w.stats.spawns == 1, 'one spawn')
  local spec = w.stats.spawns[1]
  assert(spec.workspace == 'Claude Box' and spec.domain and spec.domain.DomainName == 'unix', 'Claude Box on unix')
  assert(spec.args[1] == 'C:\\Windows\\System32\\cmd.exe' and spec.args[2] == '/d' and spec.args[3] == '/c', 'cmd /d /c')
  assert(spec.args[4] == w.base .. '\\home-hub\\pc-agent.exe' and spec.args[5] == 'view', 'pc-agent view')
  assert(spec.args[6] == SESSION and spec.args[7] == TICKET and #spec.args == 7, 'session + ticket only')
  assert(spec.set_environment_variables == nil, 'no test pipe')
  assert(r.pane == w.next_id, 'answers the new pane')
  assert(w.stats.server_starts == 0 and w.stats.default_spawns == 0, 'no server start, no default-domain tab')
end)

-- The 1.8.0 freeze: the hook set a tab title while the GUI's post-spawn resync brought back the
-- mux's empty one, and the two then bounced between GUI and mux without end.
case('a_tap_leaves_the_tab_title_exchange_settled', function()
  local w = started()
  ask(w, 'a1', show_req())
  run_until(w, w.now + 10) -- any follow-up timers the hook set
  local left = pump(w, LIMIT)
  assert(w.delivered < LIMIT and left < LIMIT and #w.to_server + #w.to_client == 0,
    string.format('GUI <-> mux tab-title messages never stop (%d+ delivered, %d tab-bar redraws): this froze the user\'s WezTerm',
      w.delivered + left, w.stats.tab_bar_redraws))
  assert(w.stats.title_msgs == 0, 'the hook changed a tab title (' .. w.stats.title_msgs .. ' title messages)')
  for id, t in pairs(w.server.tabs) do
    assert(w.tabs[id].title == t.title, 'GUI and mux agree on every tab title')
  end
end)

case('the_new_window_reaches_claude_box_in_the_mux_too', function()
  local w = started()
  ask(w, 'a1', show_req())
  local id = w.windows[1]
  assert(w.server.windows[id].ws == 'Claude Box', 'mux window workspace: ' .. tostring(w.server.windows[id].ws))
  assert(w.windows[id].ws == 'Claude Box', 'GUI window workspace')
end)

-- 1.9.1: a new Claude Box window came up at the 80x24 default inside their 211x49 window, and Claude
-- drew in its top-left quarter until the user resized their window.
case('a_new_claude_box_window_is_born_at_the_size_of_his_window', function()
  local w = started()
  ask(w, 'a1', show_req())
  local spec = w.stats.spawns[1]
  assert(spec.width == 211 and spec.height == 49, 'spawn_window size: ' .. tostring(spec.width) .. 'x' .. tostring(spec.height))
  ask(w, 'a2', show_req({ ticket = TICKET2 }))
  local tab = w.stats.spawns[2]
  assert(#w.windows == 1 and tab.width == nil and tab.height == nil, 'a tab in the existing window takes its size from it')
end)

case('no_readable_window_size_still_opens_the_tab', function()
  for _, size in ipairs({ false, { cols = 'x', rows = 49 }, { cols = 0, rows = 0 } }) do
    local w = started({ tab_size = size })
    local r = ask(w, 'a1', show_req())
    assert(r and r.ok, 'opened: ' .. tostring(r and json_encode(r)))
    local spec = w.stats.spawns[1]
    assert(spec.width == nil and spec.height == nil, 'no size: the default one')
  end
end)

case('a_rejected_window_size_falls_back_to_the_unsized_spawn', function()
  local w = started({ sized_spawn_error = 'bad width' })
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok, 'opened: ' .. tostring(r and json_encode(r)))
  assert(#w.stats.spawns == 1 and #w.windows == 1, 'one window, one tab')
  local spec = w.stats.spawns[1]
  assert(spec.width == nil and spec.height == nil, 'the retry carries no size')
end)

case('a_tap_never_fakes_input_or_skips_the_workspace_switch_guard', function()
  local w = started()
  ask(w, 'a1', show_req())
  assert(w.stats.focus == 0, 'GuiWin:focus() was called (it sends a fake Alt key press)')
  assert(w.stats.mux_set_active == 0, 'wezterm.mux.set_active_workspace was called')
  assert(w.stats.switches == 1 and w.active_ws == 'Claude Box', 'one SwitchToWorkspace action to Claude Box')
  assert(w.stats.activates >= 1, 'the tab is activated')
end)

case('already_on_claude_box_does_not_switch_again', function()
  local w = started({ active_ws = 'Claude Box' })
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok, 'opened')
  assert(w.stats.switches == 0 and #w.stats.actions == 0, 'no action needed')
end)

case('second_tap_with_its_viewer_live_reuses_the_tab', function()
  local w = started()
  local r1 = ask(w, 'a1', show_req())
  w.active_ws = 'default' -- the user went back to their work
  local r2 = ask(w, 'a2', show_req({ ticket = TICKET2, live = VIEWER }))
  assert(r2 and r2.ok and r2.reused == true and r2.pane == r1.pane and r2.viewer == VIEWER, 'reused: ' .. json_encode(r2 or {}))
  assert(#w.stats.spawns == 1, 'no second tab')
  assert(w.stats.switches == 2 and w.active_ws == 'Claude Box', 'switched back to Claude Box')
  assert(w.stats.title_msgs == 0 and w.stats.focus == 0 and w.stats.mux_set_active == 0, 'no title, focus or unguarded switch')
end)

case('second_tap_without_its_viewer_opens_a_new_tab_in_the_same_window', function()
  local w = started()
  ask(w, 'a1', show_req())
  local sets = w.stats.ws_sets
  local r2 = ask(w, 'a2', show_req({ ticket = TICKET2, live = string.rep('12', 8) }))
  assert(r2 and r2.ok and r2.reused == false, 'new tab')
  assert(#w.stats.spawns == 2 and #w.windows == 1, 'spawned into the existing Claude Box window')
  assert(w.stats.ws_sets == sets, 'no workspace change for a tab in the existing window')
  assert(w.stats.spawns[2].args[7] == TICKET2, 'the new ticket')
  assert(pump(w, LIMIT) < LIMIT and w.stats.title_msgs == 0, 'settled, no titles')
end)

case('requests_wait_until_the_gui_has_had_a_window_for_three_seconds', function()
  local w = new_world({ gui_ready = false })
  load_hook(w)
  local path = drop(w, 'a1', show_req())
  run_until(w, w.now + 5)
  assert(read(path) and not result(w, 'a1'), 'no GUI window yet: the request waits')
  w.gui_ready = true
  run_until(w, w.now + 2)
  assert(read(path) and not result(w, 'a1'), 'window for 2 s: still waiting')
  run_until(w, w.now + 2)
  local r = result(w, 'a1')
  assert(r and r.ok and not read(path), 'answered once settled')
end)

case('a_config_reload_does_not_restart_the_wait', function()
  local w = started()
  load_hook(w) -- the same GUI process evaluates the hook again (wezterm.GLOBAL kept)
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok, 'answered on the first poll after the reload')
end)

case('bad_requests_are_refused_without_a_tab', function()
  local w = started()
  local bad = {
    '{"v":1,"kind":"run","session":"' .. SESSION .. '"}',
    '{"v":2,"kind":"show","session":"' .. SESSION .. '","ticket":"' .. TICKET .. '","live":""}',
    show_req({ session = SESSION:upper() }),
    show_req({ session = SESSION .. '&calc' }),
    show_req({ ticket = VIEWER .. '.zz' }),
    show_req({ live = 'abc' }),
    show_req({ live = VIEWER .. ',&' }),
    'not json',
    '{"v":1,"kind":"show","pad":"' .. string.rep('x', 5000) .. '"}',
  }
  for i, body in ipairs(bad) do
    local r = ask(w, 'b' .. i, body)
    assert(r and r.ok == false and r.error == 'bad request', 'case ' .. i .. ': ' .. tostring(r and json_encode(r)))
  end
  assert(#w.stats.spawns == 0, 'nothing spawned')
end)

case('the_test_kind_opens_only_the_fixed_echo_tab', function()
  local w = started()
  local r = ask(w, 't1', '{"v":1,"kind":"test"}')
  assert(r and r.ok, 'opened')
  local a = w.stats.spawns[1].args
  assert(a[1] == 'C:\\Windows\\System32\\cmd.exe' and a[3] == '/k' and a[4]:match('^echo Home Hub WezTerm hook test'), 'fixed echo')
end)

case('the_test_pipe_is_set_only_when_asked', function()
  local w = started()
  ask(w, 'a1', show_req({ extra = ',"test_pipe":true' }))
  local env = w.stats.spawns[1].set_environment_variables
  assert(env and env.HOME_HUB_VIEW_PIPE == '\\\\.\\pipe\\home-hub-cbox-view-test', 'test pipe env')
end)

case('a_failing_spawn_is_answered_and_polling_goes_on', function()
  local w = started({ spawn_error = 'mux is gone' })
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok == false and r.error == 'WezTerm could not open the tab', 'answered: ' .. tostring(r and json_encode(r)))
  assert(#w.stats.errors == 1, 'logged')
  w.spawn_error = nil
  local r2 = ask(w, 'a2', show_req())
  assert(r2 and r2.ok, 'next request still served')
end)

-- feedback: never start a new WezTerm server. A spawn into a detached unix domain would attach it and run
-- their serve_command (the WezTermMux task) when their mux is down.
case('a_detached_unix_domain_is_refused_and_starts_no_server', function()
  local w = started({ domain = 'Detached' })
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok == false and r.error:match('not connected to its mux server'), 'answer: ' .. tostring(r and json_encode(r)))
  local t = ask(w, 't1', '{"v":1,"kind":"test"}')
  assert(t and t.ok == false, 'the test kind too')
  assert(#w.stats.spawns == 0 and w.stats.server_starts == 0 and w.stats.default_spawns == 0, 'nothing spawned or started')
  assert(w.stats.switches == 0 and w.active_ws == 'default', 'their window left alone')
end)

case('a_tab_kept_from_before_a_detach_is_not_reused_or_respawned', function()
  local w = started()
  local r1 = ask(w, 'a1', show_req())
  w.domain = 'Detached' -- their mux went away; the GUI detached
  w.active_ws = 'default'
  local r2 = ask(w, 'a2', show_req({ ticket = TICKET2, live = VIEWER }))
  assert(r1.ok and r2 and r2.ok == false, 'refused: ' .. tostring(r2 and json_encode(r2)))
  assert(#w.stats.spawns == 1 and w.stats.server_starts == 0 and w.stats.switches == 1, 'nothing more')
end)

case('a_missing_unix_domain_never_falls_back_to_the_default_domain', function()
  local w = started({ domain = 'missing' })
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok == false and r.error:match('no domain named unix'), 'answer: ' .. tostring(r and json_encode(r)))
  assert(#w.stats.spawns == 0 and w.stats.default_spawns == 0, 'no tab in the default domain')
end)

-- Each call_after keeps its callback in WezTerm's Lua registry for good: the 1.8.0 hook's
-- call_after-per-poll chain added 7200 per hour.
case('polling_for_an_hour_registers_one_callback', function()
  local w = new_world()
  load_hook(w)
  run_until(w, w.now + 3600)
  assert(w.stats.call_afters == 1, w.stats.call_afters .. ' call_after registrations in an hour')
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok, 'still polling after an hour')
  assert(#w.stats.errors == 0, 'no errors: ' .. table.concat(w.stats.errors, '; '))
end)

case('a_config_reload_leaves_exactly_one_poll_loop', function()
  local w = started()
  load_hook(w) -- the same GUI process evaluates the hook again (wezterm.GLOBAL kept)
  run_until(w, w.now + 2)
  local alive = 0
  for _, tm in ipairs(w.timers) do if coroutine.status(tm.co) == 'suspended' then alive = alive + 1 end end
  assert(alive == 1, alive .. ' poll loops after a reload')
  assert(w.stats.call_afters == 2, 'one registration per load')
  local r = ask(w, 'a1', show_req())
  assert(r and r.ok and #w.stats.spawns == 1, 'answered once')
end)

-- Mux hosting's Show on PC: pc-agent activates the chat's pane over the cli; the hook only brings its
-- workspace up in his window, through the same guarded action as his own keys.
local function ws_req(name)
  return string.format('{"v":1,"kind":"workspace","name":"%s"}', name)
end

case('the_workspace_kind_switches_his_window_to_an_existing_workspace', function()
  local w = started()
  w.new_window('Phone Chats') -- pc-agent's one window of chat tabs
  local r = ask(w, 'w1', ws_req('Phone Chats'))
  assert(r and r.ok == true and r.switched == true, 'answer: ' .. tostring(r and json_encode(r)))
  assert(w.stats.switches == 1 and w.active_ws == 'Phone Chats', 'one SwitchToWorkspace to Phone Chats')
  assert(#w.stats.spawns == 0 and w.stats.default_spawns == 0, 'nothing spawned')
  assert(w.stats.focus == 0 and w.stats.mux_set_active == 0 and w.stats.title_msgs == 0, 'no focus, unguarded switch or title')
  local again = ask(w, 'w2', ws_req('Phone Chats'))
  assert(again and again.ok == true and again.switched == false and w.stats.switches == 1, 'already shown: no second switch')
end)

case('the_workspace_kind_never_makes_a_workspace_or_acts_detached', function()
  local w = started({ workspaces = { 'Phone Chats' } })
  local r = ask(w, 'w1', ws_req('Nope'))
  assert(r and r.ok == false and r.error == 'no such workspace', 'unknown: ' .. tostring(r and json_encode(r)))
  for i, body in ipairs({ '{"v":1,"kind":"workspace"}', '{"v":1,"kind":"workspace","name":""}',
                          ws_req(string.rep('x', 300)) }) do
    local b = ask(w, 'wb' .. i, body)
    assert(b and b.ok == false and b.error == 'bad request', 'bad ' .. i .. ': ' .. tostring(b and json_encode(b)))
  end
  assert(w.stats.switches == 0 and w.active_ws == 'default', 'his window left alone')
  local d = started({ workspaces = { 'Phone Chats' }, domain = 'Detached' })
  local rd = ask(d, 'w1', ws_req('Phone Chats'))
  assert(rd and rd.ok == false and d.stats.switches == 0 and d.stats.server_starts == 0, 'detached: refused, nothing started')
end)

-- ------------------------------------------------------------------ run
local passed, failed = 0, 0
for _, c in ipairs(cases) do
  local ok, err = pcall(c.f)
  if ok then
    passed = passed + 1
    print('ok ' .. c.name)
  else
    failed = failed + 1
    print('FAIL ' .. c.name .. ': ' .. tostring(err))
  end
end
os.getenv, os.time = real_getenv, real_time
print(string.format('%d passed, %d failed', passed, failed))
os.exit(failed == 0 and 0 or 1)
