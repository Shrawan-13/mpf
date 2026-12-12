-- mpf.ui — declarative UI for MPF apps (LuaJIT).
--
-- Elements are plain tables created with ui.h(type, props, ...children).
-- A reconciler keeps component instances (keyed by tree path + key),
-- diffs props/children, and only calls the native host bridge
-- (global MPF_HOST, provided by the runtime) for actual changes.
--
-- Host bridge contract (implemented in C/JNI + Kotlin UiHost):
--   MPF_HOST.createView(type) -> id
--   MPF_HOST.destroyView(id)
--   MPF_HOST.setProp(id, key, value)        value: string|number|boolean|nil
--   MPF_HOST.setHandler(id, eventName)      Kotlin attaches the listener;
--                                           Lua callbacks live in the global
--                                           __MPF_EVENT_HANDLERS table:
--                                           handlers["<id>:<event>"] = fn(payload)
--   MPF_HOST.appendChild(parentId, childId) parentId 0 = host root container
--   MPF_HOST.removeChild(parentId, childId)
--   MPF_HOST.applyLayout(rootId)
--   MPF_HOST.requestFrame()                 schedule __mpf_frame_tick(nowMs)
--
-- Host element types: View, Text, Button, TextInput, ScrollView, Image,
-- Modal, Sheet. Style props are flexbox (Yoga) + a few visual props,
-- flattened from props.style (table or array of tables).

local M = {}

local HOST = _G.MPF_HOST
if not HOST then
  error("mpf.ui: MPF_HOST bridge unavailable (mpf.ui must run inside an MPF host)")
end

local handlers = {}
_G.__MPF_EVENT_HANDLERS = handlers

----------------------------------------------------------------------
-- elements
----------------------------------------------------------------------

local function isElement(v)
  return type(v) == "table" and v.__mpf_element == true
end

local function flattenChildrenInto(out, c)
  if c == nil then return end
  if type(c) == "table" and not isElement(c) and #c > 0 then
    -- array of children passed as a single argument: splice it in
    for _, cc in ipairs(c) do flattenChildrenInto(out, cc) end
  else
    out[#out + 1] = c
  end
end

function M.h(type_, props, ...)
  -- Count varargs explicitly: children may contain nil holes (e.g. a
  -- conditionally-nil Modal before a Sheet sibling). `#`/`ipairs` would
  -- silently truncate at the first nil.
  local n = select("#", ...)
  local children = { ... }
  -- allow h(type, child...) with props omitted
  if type(props) ~= "table" or isElement(props) then
    table.insert(children, 1, props)
    n = n + 1
    props = {}
  end
  local flat = {}
  for i = 1, n do flattenChildrenInto(flat, children[i]) end
  return {
    __mpf_element = true,
    type = type_,
    props = props or {},
    children = flat,
  }
end
M.createElement = M.h

-- host type names, handy as ui.h(ui.View, ...)
M.View = "View"
M.Text = "Text"
M.Button = "Button"
M.TextInput = "TextInput"
M.ScrollView = "ScrollView"
M.Image = "Image"
M.Modal = "Modal"
M.Sheet = "Sheet"

----------------------------------------------------------------------
-- hooks
----------------------------------------------------------------------

local currentInstance = nil
local pendingEffects = {}
local renderRoot -- forward declaration

local function hookSlot(inst)
  inst.hookIndex = inst.hookIndex + 1
  local idx = inst.hookIndex
  if inst.hooks[idx] == nil then inst.hooks[idx] = {} end
  return inst.hooks[idx]
end

function M.useState(initial)
  local inst = currentInstance
  assert(inst, "mpf.ui: useState called outside a component render")
  local slot = hookSlot(inst)
  if not slot.init then
    slot.init = true
    slot.value = initial
  end
  local setValue = function(v)
    local nv = v
    if type(v) == "function" then nv = v(slot.value) end
    if nv ~= slot.value then
      slot.value = nv
      renderRoot()
    end
  end
  return slot.value, setValue
end

local function depsEqual(a, b)
  if a == b then return true end
  if type(a) ~= "table" or type(b) ~= "table" then return false end
  if #a ~= #b then return false end
  for i = 1, #a do
    if a[i] ~= b[i] then return false end
  end
  return true
end

function M.useEffect(fn, deps)
  local inst = currentInstance
  assert(inst, "mpf.ui: useEffect called outside a component render")
  local slot = hookSlot(inst)
  slot.effectFn = fn
  slot.effectDeps = deps
  pendingEffects[#pendingEffects + 1] = slot
end

local function runEffects()
  for _, slot in ipairs(pendingEffects) do
    if not slot.ran or not depsEqual(slot.prevDeps, slot.effectDeps) then
      if slot.cleanup then
        local c = slot.cleanup
        slot.cleanup = nil
        c()
      end
      if slot.effectFn then
        local ret = slot.effectFn()
        slot.cleanup = type(ret) == "function" and ret or nil
      end
      slot.ran = true
      slot.prevDeps = slot.effectDeps
    end
  end
  pendingEffects = {}
end

----------------------------------------------------------------------
-- props / styles
----------------------------------------------------------------------

local function flattenStyle(style, out)
  if type(style) ~= "table" then return end
  if style[1] ~= nil and type(style[1]) == "table" then
    for _, s in ipairs(style) do flattenStyle(s, out) end
  else
    for k, v in pairs(style) do out[k] = v end
  end
end

local function styleMap(props)
  local o = {}
  if props and props.style then flattenStyle(props.style, o) end
  return o
end

local function eventName(prop)
  local name = prop:sub(3) -- strip "on"
  return name:sub(1, 1):lower() .. name:sub(2)
end

local function isEventProp(k)
  return type(k) == "string" and k:sub(1, 2) == "on" and #k > 2
end

local function applyProps(hostId, prev, nextProps, textContent, prevText)
  prev = prev or {}
  -- style diffs (flattened to individual host props)
  local ps, ns = styleMap(prev), styleMap(nextProps)
  for k, v in pairs(ns) do
    if ps[k] ~= v then HOST.setProp(hostId, k, v) end
  end
  for k in pairs(ps) do
    if ns[k] == nil then HOST.setProp(hostId, k, nil) end
  end
  -- direct props
  local skip = { style = true, children = true, key = true }
  for k, v in pairs(nextProps) do
    if not skip[k] then
      if isEventProp(k) then
        if prev[k] ~= v then
          local ev = eventName(k)
          handlers[hostId .. ":" .. ev] = v
          if v ~= nil then HOST.setHandler(hostId, ev) end
        end
      else
        local val = v
        if k == "source" and type(v) == "table" then
          val = v.uri or v.resource
        end
        if prev[k] ~= v then HOST.setProp(hostId, k, val) end
      end
    end
  end
  for k in pairs(prev) do
    if nextProps[k] == nil and not skip[k] then
      if isEventProp(k) then
        handlers[hostId .. ":" .. eventName(k)] = nil
      else
        HOST.setProp(hostId, k, nil)
      end
    end
  end
  -- Text content (string children of a Text element)
  if textContent ~= nil and textContent ~= prevText then
    HOST.setProp(hostId, "text", textContent)
  end
end

----------------------------------------------------------------------
-- reconciler
----------------------------------------------------------------------

local function collectText(children)
  local parts = {}
  local function walk(list)
    for _, c in ipairs(list or {}) do
      if type(c) == "string" or type(c) == "number" then
        parts[#parts + 1] = tostring(c)
      elseif isElement(c) then
        walk(c.children)
      end
    end
  end
  walk(children)
  return table.concat(parts)
end

local function normalizeChildren(children, parentType)
  local out = {}
  for _, c in ipairs(children or {}) do
    if c == nil or c == false or c == true then
      -- skip holes
    elseif type(c) == "string" or type(c) == "number" then
      out[#out + 1] = M.h("Text", {}, tostring(c))
    elseif isElement(c) then
      out[#out + 1] = c
    end
  end
  return out
end

local function hostIdOf(inst)
  if inst == nil then return nil end
  if inst.hostId then return inst.hostId end
  return hostIdOf(inst.child)
end

local destroyInstance -- forward

local function destroyHostSubtree(inst, parentId)
  if inst.kind == "comp" then
    for _, slot in ipairs(inst.hooks or {}) do
      if type(slot) == "table" and slot.cleanup then
        local c = slot.cleanup
        slot.cleanup = nil
        c()
      end
    end
    destroyInstance(inst.child, parentId)
    return
  end
  for _, c in ipairs(inst.children or {}) do
    destroyInstance(c, inst.hostId)
  end
  if inst.child then destroyInstance(inst.child, inst.hostId) end
  if parentId and parentId ~= 0 then
    HOST.removeChild(parentId, inst.hostId)
  end
  HOST.destroyView(inst.hostId)
  -- drop this view's event handlers
  local prefix = inst.hostId .. ":"
  local dead = {}
  for k in pairs(handlers) do
    if k:sub(1, #prefix) == prefix then dead[#dead + 1] = k end
  end
  for _, k in ipairs(dead) do handlers[k] = nil end
end

destroyInstance = destroyHostSubtree

local renderElement -- forward

local function sameArray(a, b)
  if a == b then return true end
  if type(a) ~= "table" or type(b) ~= "table" then return false end
  if #a ~= #b then return false end
  for i = 1, #a do
    if a[i] ~= b[i] then return false end
  end
  return true
end

local function reconcileChildren(inst, el, path)
  local kids = normalizeChildren(el.children, el.type)
  local prevKids = inst.children or {}

  local keyed = {}
  local unkeyed = {}
  for _, pc in ipairs(prevKids) do
    local k = pc.props and pc.props.key
    if k ~= nil then
      keyed[tostring(k)] = pc
    else
      unkeyed[#unkeyed + 1] = pc
    end
  end

  local used = {}
  local result = {}
  local ui = 1
  for i, child in ipairs(kids) do
    local k = child.props and child.props.key
    local pc = nil
    if k ~= nil then
      pc = keyed[tostring(k)]
    else
      pc = unkeyed[ui]
      ui = ui + 1
    end
    if pc then used[pc] = true end
    local segment = (k ~= nil) and ("k" .. tostring(k)) or tostring(i)
    local childPath = path .. "/" .. segment .. ":" .. tostring(child.type)
    local ci = renderElement(child, inst.hostId, childPath, pc)
    if ci then result[#result + 1] = ci end
  end

  for _, pc in ipairs(prevKids) do
    if not used[pc] then destroyInstance(pc, inst.hostId) end
  end

  -- sync native child order only when it actually changed
  local order = {}
  for _, ci in ipairs(result) do
    local hid = hostIdOf(ci)
    if hid then order[#order + 1] = hid end
  end
  if not sameArray(inst._order, order) then
    if inst._order then
      for _, hid in ipairs(inst._order) do
        HOST.removeChild(inst.hostId, hid)
      end
    end
    for _, hid in ipairs(order) do
      HOST.appendChild(inst.hostId, hid)
    end
    inst._order = order
  end

  return result
end

renderElement = function(el, parentId, path, prev)
  if el == nil then
    if prev then destroyInstance(prev, parentId) end
    return nil
  end
  if prev and prev.type ~= el.type then
    destroyInstance(prev, parentId)
    prev = nil
  end

  if type(el.type) == "function" then
    local inst = prev or {
      kind = "comp",
      type = el.type,
      path = path,
      hooks = {},
      hookIndex = 0,
      props = {},
      child = nil,
    }
    inst.hookIndex = 0
    local props = {}
    for k, v in pairs(el.props) do props[k] = v end
    props.children = el.children
    currentInstance = inst
    local ok, out = pcall(el.type, props)
    currentInstance = nil
    if not ok then error(out, 0) end
    inst.child = renderElement(out, parentId, path, inst.child)
    inst.props = el.props
    return inst
  end

  -- host element
  local inst = prev
  if not inst then
    local id = HOST.createView(el.type)
    inst = {
      kind = "host",
      type = el.type,
      path = path,
      hostId = id,
      props = {},
      children = {},
      child = nil,
      text = nil,
      _order = nil,
    }
  end

  local textContent = nil
  if el.type == "Text" then
    textContent = collectText(el.children)
  end
  applyProps(inst.hostId, inst.props, el.props, textContent, inst.text)
  inst.text = textContent

  if el.type ~= "Text" then
    inst.children = reconcileChildren(inst, el, path)
  end
  inst.props = el.props
  return inst
end

----------------------------------------------------------------------
-- root render
----------------------------------------------------------------------

local rootElement = nil
local rootInstance = nil
local rootHostId = nil
local rendering = false
local renderPending = false

renderRoot = function()
  if rendering then
    renderPending = true
    return
  end
  if rootElement == nil then return end
  rendering = true
  pendingEffects = {}
  local ok, err = pcall(function()
    rootInstance = renderElement(rootElement, 0, "root", rootInstance)
  end)
  rendering = false
  if not ok then
    pendingEffects = {}
    error(err, 0)
  end
  runEffects()
  local rid = hostIdOf(rootInstance)
  if rid then
    -- attach the root view to the host's full-screen container (parent 0)
    if rid ~= rootHostId then
      if rootHostId then HOST.removeChild(0, rootHostId) end
      HOST.appendChild(0, rid)
      rootHostId = rid
    end
    HOST.applyLayout(rid)
  end
  if renderPending then
    renderPending = false
    renderRoot()
  end
end

function M.render(element)
  rootElement = element
  renderRoot()
  return true
end

----------------------------------------------------------------------
-- animation (host frame clock)
----------------------------------------------------------------------

M.easing = {
  linear = function(t) return t end,
  easeInQuad = function(t) return t * t end,
  easeOutQuad = function(t) return 1 - (1 - t) * (1 - t) end,
  easeOutCubic = function(t) return 1 - (1 - t) ^ 3 end,
  easeInOutCubic = function(t)
    if t < 0.5 then return 4 * t * t * t end
    local u = -2 * t + 2
    return 1 - (u * u * u) / 2
  end,
}

local animations = {}

local function animTick(nowMs)
  local alive = {}
  for _, a in ipairs(animations) do
    if a.start == nil then a.start = nowMs end
    local t = (nowMs - a.start) / math.max(a.duration, 1)
    if t >= 1 then
      a.onUpdate(a.to)
      if a.onDone then a.onDone() end
    else
      a.onUpdate(a.from + (a.to - a.from) * a.ease(math.max(t, 0)))
      alive[#alive + 1] = a
    end
  end
  animations = alive
  if #animations > 0 and HOST.requestFrame then
    HOST.requestFrame()
  end
end
_G.__mpf_frame_tick = animTick

-- opts: {from, to, duration(ms), easing=function|string, onUpdate(x), onDone}
function M.animate(opts)
  local ease = opts.easing
  if type(ease) == "string" then ease = M.easing[ease] or M.easing.linear end
  local anim = {
    from = opts.from or 0,
    to = opts.to or 0,
    duration = opts.duration or 300,
    ease = ease or M.easing.linear,
    onUpdate = opts.onUpdate or function() end,
    onDone = opts.onDone,
    start = nil,
  }
  animations[#animations + 1] = anim
  if HOST.requestFrame then HOST.requestFrame() end
  local handle = {}
  function handle.cancel()
    for i, a in ipairs(animations) do
      if a == anim then
        table.remove(animations, i)
        break
      end
    end
  end
  return handle
end

-- animate a state setter's number from current-ish from to `to`
function M.timing(setter, from, to, duration, easingName, onDone)
  return M.animate({
    from = from,
    to = to,
    duration = duration,
    easing = easingName,
    onUpdate = function(x) setter(x) end,
    onDone = onDone,
  })
end

function M.useAnimatedValue(initial)
  local v, setV = M.useState(initial)
  return { value = v, set = function(nv) setV(nv) end }, v
end

----------------------------------------------------------------------
-- convenience components
----------------------------------------------------------------------

local function childrenText(props)
  return collectText(props.children or {})
end

function M.Button(props)
  local p = {}
  for k, v in pairs(props) do
    if k ~= "children" then p[k] = v end
  end
  if p.title == nil then p.title = childrenText(props) end
  return M.h("Button", p)
end

-- Modal/Sheet accept children either via h(ui.Modal, props, ...) (props.children)
-- or by direct call ui.Modal(props, ...) (varargs) — support both.
function M.Modal(props, ...)
  if not props.visible then return nil end
  local kids = props.children
  if kids == nil then kids = { ... } end
  local p = {
    visible = true,
    animationType = props.animationType,
    onRequestClose = props.onRequestClose,
    style = props.style,
  }
  return M.h("Modal", p, kids)
end

function M.Sheet(props, ...)
  if not props.visible then return nil end
  local kids = props.children
  if kids == nil then kids = { ... } end
  local p = {
    visible = true,
    animationType = props.animationType or "slide",
    onRequestClose = props.onRequestClose,
    style = props.style,
  }
  return M.h("Sheet", p, kids)
end

-- Stack navigator: screens = {name = componentFn}; current screen gets
-- props.navigation = {push(name, params), pop(), replace(name, params)}.
function M.Navigator(props)
  local screens = props.screens or {}
  local initial = props.initial or next(screens)
  local stack, setStack = M.useState({ { name = initial, params = props.initialParams } })

  local function copyStack()
    local out = {}
    for i, e in ipairs(stack) do out[i] = e end
    return out
  end

  local navigation = {
    push = function(name, params)
      local s = copyStack()
      s[#s + 1] = { name = name, params = params }
      setStack(s)
    end,
    pop = function()
      if #stack > 1 then
        local s = copyStack()
        table.remove(s)
        setStack(s)
      end
    end,
    replace = function(name, params)
      local s = copyStack()
      s[#s] = { name = name, params = params }
      setStack(s)
    end,
  }
  navigation.goBack = navigation.pop

  local top = stack[#stack]
  local screen = top and screens[top.name]
  if not screen then
    return M.h("View", { style = { flex = 1 } })
  end
  return M.h(
    "View",
    { style = { flex = 1 } },
    M.h(screen, { navigation = navigation, route = top.name, params = top.params })
  )
end

return M
