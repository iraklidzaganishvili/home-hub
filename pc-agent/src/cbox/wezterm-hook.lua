-- Home Hub: "Show on PC" tabs inside the user's own WezTerm (workspace "Claude Box", one tab per chat).
--
-- pc-agent writes this file to %LOCALAPPDATA%\home-hub\wezterm-hook.lua (embedded in pc-agent.exe,
-- rewritten only when it changes; WezTerm picks a new copy up on its next config reload). the user's
-- ~/.wezterm.lua loads it with two lines before `return config` (a missing or broken hook only logs):
--
--   -- Home Hub: Show on PC tabs (...; remove these 2 lines to uninstall)
--   do local ok, e = pcall(dofile, (os.getenv('LOCALAPPDATA') or '') .. '\\home-hub\\wezterm-hook.lua') if not ok then wezterm.log_warn('Home Hub hook: ' .. tostring(e)) end end
--
-- It runs only in the GUI process (wezterm.gui is nil in the mux server and in `wezterm cli`). Every
-- 0.5 s it looks for requests pc-agent dropped into %LOCALAPPDATA%\home-hub\wez-requests\<id>.json and
-- answers each with <id>.result. Kind "workspace" names one of his existing workspaces: his window
-- switches to it (mux hosting's Show on PC). Kind "show" names a chat (session id + one-use viewer ticket); this
-- file builds the command itself: only `cmd.exe /d /c <LOCALAPPDATA>\home-hub\pc-agent.exe view <id>
-- <ticket>` (or a fixed echo for kind "test") ever runs. Nothing from the request reaches a command
-- line unchecked. Tabs go to the user's own mux (the `unix` domain their GUI is connected to), so they run at
-- that mux's level (the decision). A chat's existing tab is focused only when the viewer this hook
-- started in it (its ticket id) is among the PC viewers pc-agent's broker lists as attached (`live`);
-- otherwise a new tab replaces it. pc-agent reports
-- success to the phone only once the new tab's viewer has attached; a viewer that fails exits 0, so
-- its tab closes by itself under any exit_behavior.
--
-- This code runs on the GUI's main thread, so it only does what the user's own keys do (spawn a tab,
-- activate it, the SwitchToWorkspace action), and never:
--   * set a tab title: their GUI (a client of their mux) and the mux echo every tab-title change to each
--     other with the value, no debounce. Two different titles in flight (ours, then the empty one the
--     GUI's resync after a spawn brings back) bounce between them forever, and each bounce re-runs
--     their tab-bar Lua; that froze their WezTerm ("not responding") on both 1.8.0 taps. The tab shows
--     its pane's title, which the viewer and Claude set inside the terminal (never synced back).
--   * focus a window (GuiWin:focus() fakes an Alt key press with SendInput) or call
--     wezterm.mux.set_active_workspace (skips the GUI's own workspace-switch guard).
--   * act while the GUI is still starting and attaching to the mux (the first SETTLE seconds).
--   * start a WezTerm server: it spawns only into the `unix` domain while that is attached (a spawn
--     into a detached domain attaches it, which runs their serve_command, the WezTermMux task, when their
--     mux is down); otherwise it answers an error and does nothing. pc-agent never starts their GUI.
--   * leave a registration per poll: each wezterm.time.call_after call keeps its callback in the Lua
--     registry for good (time-funcs wrap_callback), so one call_after per load runs a sleep loop.
local wezterm = require 'wezterm'
if not wezterm.gui then return end

local WORKSPACE = 'Claude Box'
local DOMAIN = 'unix'
local POLL = 0.5
local POLL_MS = 500
local SETTLE = 3
local MAX_REQUEST = 4096

local base = os.getenv('LOCALAPPDATA')
if not base or base == '' then return end
local DIR = base .. '\\home-hub\\wez-requests'
local EXE = base .. '\\home-hub\\pc-agent.exe'
local CMD = (os.getenv('SystemRoot') or 'C:\\Windows') .. '\\System32\\cmd.exe'
local TEST_PIPE = '\\\\.\\pipe\\home-hub-cbox-view-test'
local G = wezterm.GLOBAL

local decode = (wezterm.serde and wezterm.serde.json_decode) or wezterm.json_parse
local encode = (wezterm.serde and wezterm.serde.json_encode) or wezterm.json_encode

-- cmd.exe would act on these in the tab's `cmd /d /c` line.
local function cmd_safe(s) return not s:find('[%c%%%^&|<>!"]') end

local function is_session(s)
  return type(s) == 'string' and s == s:lower()
    and s:match('^%x%x%x%x%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%x%x%x%x%x%x%x%x$') ~= nil
end

local function is_ticket(s)
  if type(s) ~= 'string' or s ~= s:lower() then return false end
  local id, secret = s:match('^(%x+)%.(%x+)$')
  return id ~= nil and #id == 16 and #secret == 64
end

-- The tab this hook opened for `key`, if it still is ours (same pane and tab, in WORKSPACE), and the
-- ticket id of the viewer it started there.
local function live_tab(key)
  local known = G['home_hub_tab_' .. key]
  if type(known) ~= 'string' then return nil end
  local pane_id, tab_id, viewer = known:match('^(%d+):(%d+):(%w+)$')
  if not pane_id then return nil end
  local ok, pane = pcall(wezterm.mux.get_pane, tonumber(pane_id))
  if not ok or not pane then return nil end
  local tab = pane:tab()
  if not tab or tab:tab_id() ~= tonumber(tab_id) then return nil end
  local window = tab:window()
  if not window or window:get_workspace() ~= WORKSPACE then return nil end
  return pane, tab, viewer
end

local function claude_box_window()
  for _, window in ipairs(wezterm.mux.all_windows()) do
    if window:get_workspace() == WORKSPACE then return window end
  end
end

-- Their `unix` domain while their GUI is attached to it, else nil and the phone's reason.
local function attached_domain()
  local ok, domain = pcall(wezterm.mux.get_domain, DOMAIN)
  if not ok or not domain then return nil, 'WezTerm has no domain named unix (their mux)' end
  local got, state = pcall(function() return domain:state() end)
  if not got or state ~= 'Attached' then
    return nil, 'WezTerm on the PC is not connected to its mux server. Reconnect it there first.'
  end
  return domain
end

-- Cols and rows of the tab area of their GUI window (its active tab), or nil. A window made by
-- wezterm.mux.spawn_window without a size starts at config.initial_cols x initial_rows (their config
-- sets neither: 80x24). Its viewer then read 80x24 and Claude drew in the top-left quarter of the
-- tab until the user resized their window (1.9.1).
local function gui_tab_size()
  local gui = wezterm.gui.gui_windows()[1]
  if not gui then return nil end
  local ok, size = pcall(function() return gui:active_tab():get_size() end)
  if not ok or type(size) ~= 'table' then return nil end
  local cols, rows = tonumber(size.cols), tonumber(size.rows)
  if not cols or not rows or cols < 2 or rows < 2 or cols > 1000 or rows > 1000 then return nil end
  return math.floor(cols), math.floor(rows)
end

-- Activate the tab and bring WORKSPACE up in their window the way their own workspace keys do.
local function show(tab, pane)
  pcall(function() tab:activate() end)
  local gui = wezterm.gui.gui_windows()[1]
  if not gui then return end
  local ok, active = pcall(function() return gui:active_workspace() end)
  if ok and active == WORKSPACE then return end
  -- SwitchToWorkspace spawns a default tab into an empty workspace: only switch to an existing one.
  if not claude_box_window() then return end
  pcall(function() gui:perform_action(wezterm.action.SwitchToWorkspace { name = WORKSPACE }, pane) end)
end

-- `live`: comma-separated ticket ids (16 lowercase hex each), or ''. A set, or nil when malformed.
local function live_set(s)
  if type(s) ~= 'string' or #s > 17 * 16 then return nil end
  local set = {}
  if s == '' then return set end
  for part in (s .. ','):gmatch('([^,]*),') do
    if #part ~= 16 or not part:match('^[0-9a-f]+$') then return nil end
    set[part] = true
  end
  return set
end

-- kind "workspace" (mux hosting's Show on PC): bring the named workspace up in his window, the way his
-- own workspace keys do. pc-agent activates the chat's pane over the cli itself; the cli can't switch
-- the GUI's workspace. Only an existing workspace: SwitchToWorkspace would make a new one.
local MAX_WORKSPACE = 256

local function switch_workspace(req)
  local name = req.name
  if type(name) ~= 'string' or name == '' or #name > MAX_WORKSPACE or name:find('%c') then
    return { ok = false, error = 'bad request' }
  end
  local known = false
  for _, ws in ipairs(wezterm.mux.get_workspace_names()) do
    if ws == name then known = true end
  end
  if not known then return { ok = false, error = 'no such workspace' } end
  local _, why = attached_domain()
  if why then return { ok = false, error = why } end
  local gui = wezterm.gui.gui_windows()[1]
  if not gui then return { ok = false, error = 'WezTerm has no window' } end
  local ok, active = pcall(function() return gui:active_workspace() end)
  if ok and active == name then return { ok = true, switched = false } end
  gui:perform_action(wezterm.action.SwitchToWorkspace { name = name }, gui:active_pane())
  return { ok = true, switched = true }
end

local function open(req)
  local key, args, env, viewer, live
  if req.kind == 'workspace' then return switch_workspace(req) end
  if req.kind == 'test' then
    key, viewer = 'test', 'test'
    args = { CMD, '/d', '/k', 'echo Home Hub WezTerm hook test. Close this tab.' }
  elseif req.kind == 'show' then
    live = live_set(req.live)
    if not is_session(req.session) or not is_ticket(req.ticket) or not live then
      return { ok = false, error = 'bad request' }
    end
    viewer = req.ticket:sub(1, 16)
    if not cmd_safe(EXE) then return { ok = false, error = 'pc-agent path is not usable' } end
    key = req.session
    args = { CMD, '/d', '/c', EXE, 'view', req.session, req.ticket }
    if req.test_pipe == true then env = { HOME_HUB_VIEW_PIPE = TEST_PIPE } end
  else
    return { ok = false, error = 'bad request' }
  end
  local domain, why = attached_domain()
  if not domain then return { ok = false, error = why } end
  local pane, tab, running = live_tab(key)
  if pane and req.kind == 'show' and not live[running] then
    -- Its own viewer is gone (or never attached): never focus a dead tab; a new one replaces it.
    G['home_hub_tab_' .. key] = nil
    pane, tab = nil, nil
  end
  if pane then
    show(tab, pane)
    return { ok = true, pane = pane:pane_id(), reused = true, viewer = running }
  end
  local spec = { args = args, cwd = os.getenv('USERPROFILE'), set_environment_variables = env,
    domain = { DomainName = DOMAIN } }
  local window = claude_box_window()
  if window then
    tab, pane = window:spawn_tab(spec)
  else
    spec.workspace = WORKSPACE
    -- Born at the size their window shows it at (a tab in an existing window takes that window's size).
    -- A size WezTerm rejects (or no readable size) falls back to the old unsized spawn.
    local sized, cols, rows = pcall(gui_tab_size)
    if sized and cols then
      spec.width, spec.height = cols, rows
      local ok, t, p, win = pcall(wezterm.mux.spawn_window, spec)
      if ok then
        tab, pane, window = t, p, win
      else
        wezterm.log_warn('Home Hub hook: sized spawn_window failed, default size: ' .. tostring(t))
        spec.width, spec.height = nil, nil
      end
    end
    if not window then tab, pane, window = wezterm.mux.spawn_window(spec) end
    -- The unix (client) domain creates the window in their mux under the GUI's active workspace and
    -- keeps WORKSPACE only on the GUI side; a workspace change is what it sends to the mux. (Unlike
    -- titles this settles: both sides send the window's current workspace, not the changed value.)
    window:set_workspace(WORKSPACE .. ' ')
    window:set_workspace(WORKSPACE)
  end
  G['home_hub_tab_' .. key] = string.format('%d:%d:%s', pane:pane_id(), tab:tab_id(), viewer)
  show(tab, pane)
  return { ok = true, pane = pane:pane_id(), reused = false }
end

local function answer(id, result)
  local path = DIR .. '\\' .. id .. '.result'
  local f = io.open(path .. '.tmp', 'wb')
  if not f then return end
  f:write(encode(result))
  f:close()
  os.remove(path)
  os.rename(path .. '.tmp', path)
end

local function handle(path, id)
  local f = io.open(path, 'rb')
  if not f then return end
  local text = f:read(MAX_REQUEST + 1)
  f:close()
  os.remove(path)
  local result
  if not text or #text > MAX_REQUEST then
    result = { ok = false, error = 'bad request' }
  else
    local parsed, req = pcall(decode, text)
    if not parsed or type(req) ~= 'table' or req.v ~= 1 then
      result = { ok = false, error = 'bad request' }
    else
      local done, value = pcall(open, req)
      if done then
        result = value
      else
        wezterm.log_error('Home Hub hook: ' .. tostring(value))
        result = { ok = false, error = 'WezTerm could not open the tab' }
      end
    end
  end
  answer(id, result)
end

local function scan()
  local ok, entries = pcall(wezterm.read_dir, DIR)
  if not ok or type(entries) ~= 'table' then return end
  for _, path in ipairs(entries) do
    local id = path:match('[\\/]([%w%-]+)%.json$')
    if id and #id <= 64 then handle(path, id) end
  end
end

-- <DIR>\.hook: when this hook was last loaded and its last error (WezTerm's own log is not on disk).
local function status(text)
  local f = io.open(DIR .. '\\.hook', 'wb')
  if f then f:write(os.date('!%Y-%m-%dT%H:%M:%SZ ') .. text .. '\n') f:close() end
end

-- This GUI process has had a window for SETTLE seconds (wezterm.GLOBAL outlives config reloads).
local function settled()
  if #wezterm.gui.gui_windows() == 0 then return false end
  G.home_hub_since = G.home_hub_since or os.time()
  return os.time() - G.home_hub_since >= SETTLE
end

local function tick()
  local ok, e = pcall(function() if settled() then scan() end end)
  if not ok then
    wezterm.log_error('Home Hub hook: ' .. tostring(e))
    status('error: ' .. tostring(e))
  end
end

-- The poll loop: one call_after per load of this file, then wezterm.sleep_ms between ticks. Only the
-- config generation WezTerm runs fires its call_after (time-funcs checks it), and its loop takes over
-- by bumping home_hub_loop: an older generation's loop sees that and ends.
local function loop()
  G.home_hub_loop = (G.home_hub_loop or 0) + 1
  local me = G.home_hub_loop
  while G.home_hub_loop == me do
    tick()
    wezterm.sleep_ms(POLL_MS)
  end
end

status('loaded')
wezterm.time.call_after(POLL, loop)
