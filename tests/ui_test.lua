-- Host-side test for mpf.ui against a mock MPF_HOST. Run from repo root:
--   luajit tests/ui_test.lua
package.path = "runtime/lua/?.lua;runtime/lua/?/init.lua;" .. package.path

local nextId = 0
local views = {} -- id -> {type, props, children[]}
local layouts = 0

_G.MPF_HOST = {
  createView = function(t)
    nextId = nextId + 1
    views[nextId] = { type = t, props = {}, children = {} }
    return nextId
  end,
  destroyView = function(id) views[id] = nil end,
  setProp = function(id, k, v)
    assert(views[id], "setProp on dead view " .. tostring(id))
    views[id].props[k] = v
  end,
  setHandler = function(id, ev)
    views[id].props["__handler_" .. ev] = true
  end,
  appendChild = function(p, c)
    if p == 0 then
      _G.__test_roots = _G.__test_roots or {}
      table.insert(_G.__test_roots, c)
      return
    end
    assert(views[p], "appendChild bad parent " .. tostring(p))
    table.insert(views[p].children, c)
    views[c].parent = p
  end,
  removeChild = function(p, c)
    if p == 0 then
      local roots = _G.__test_roots or {}
      for i, ch in ipairs(roots) do
        if ch == c then table.remove(roots, i) break end
      end
      return
    end
    if not views[p] then return end
    for i, ch in ipairs(views[p].children) do
      if ch == c then table.remove(views[p].children, i) break end
    end
  end,
  applyLayout = function(root) layouts = layouts + 1; _G.__test_root = root end,
  requestFrame = function() end,
}

local ui = require("mpf.ui")

local function findAll(t)
  local out = {}
  for id, v in pairs(views) do
    if v.type == t then out[#out + 1] = id end
  end
  table.sort(out)
  return out
end

local function textOf(id)
  return views[id] and views[id].props.text
end

-- 1) counter with useState + press event through the handler registry
local function Counter()
  local n, setN = ui.useState(0)
  return ui.h("View", { style = { flex = 1 } },
    ui.h("Text", { style = { color = "#111111" } }, "Count ", tostring(n)),
    ui.h("Button", { title = "inc", onPress = function() setN(n + 1) end }))
end

ui.render(ui.h(Counter))
assert(_G.__test_roots and #_G.__test_roots == 1,
  "root view must be appended to host parent 0")
local texts = findAll("Text")
assert(#texts == 1 and textOf(texts[1]) == "Count 0", "initial text wrong: " .. tostring(textOf(texts[1])))
local buttons = findAll("Button")
assert(#buttons == 1, "button missing")
assert(views[buttons[1]].props.__handler_press, "press handler not registered")

_G.__MPF_EVENT_HANDLERS[buttons[1] .. ":press"]()
assert(textOf(texts[1]) == "Count 1", "after press text wrong: " .. tostring(textOf(texts[1])))
_G.__MPF_EVENT_HANDLERS[buttons[1] .. ":press"]()
assert(textOf(texts[1]) == "Count 2", "after 2nd press text wrong")
print("ok 1: useState + press events")

-- 2) prop updates only touch changed views (same ids reused)
local textIdBefore = texts[1]
ui.render(ui.h(Counter))
assert(findAll("Text")[1] == textIdBefore, "text view was recreated")
assert(textOf(textIdBefore) == "Count 2", "state not preserved across re-render")
print("ok 2: state preserved, views reused")

-- 3) conditional modal mounts/unmounts
local showModal
local function ModalDemo()
  local show, setShow = ui.useState(false)
  showModal = setShow
  return ui.h("View", { style = { flex = 1 } },
    ui.h("Button", { title = "open", onPress = function() setShow(true) end }),
    ui.Modal({ visible = show }, ui.h("Text", {}, "inside modal")))
end
ui.render(ui.h(ModalDemo))
assert(#findAll("Modal") == 0, "modal should start hidden")
showModal(true)
assert(#findAll("Modal") == 1, "modal should mount when visible")
showModal(false)
assert(#findAll("Modal") == 0, "modal should unmount when hidden")
print("ok 3: modal mount/unmount")

-- 4) keyed reorder keeps state attached to keys
local function Item(props)
  local label = ui.useState(props.label)
  return ui.h("Text", {}, label)
end
local order = { "a", "b" }
local function Reorder()
  local kids = {}
  for _, k in ipairs(order) do
    kids[#kids + 1] = ui.h(Item, { key = k, label = k })
  end
  return ui.h("View", {}, kids)
end
ui.render(ui.h(Reorder))
order = { "b", "a" }
ui.render(ui.h(Reorder))
local rootLayoutId = _G.__test_root
local rootChildren = views[rootLayoutId].children
assert(#rootChildren == 2, "reorder: expected 2 children")
local firstText = textOf(rootChildren[1])
assert(firstText == "b", "reorder: first child should be b, got " .. tostring(firstText))
print("ok 4: keyed reorder")

-- 5) Navigator push/pop
local function Home(props)
  return ui.h("View", {},
    ui.h("Text", {}, "home"),
    ui.h("Button", { title = "go", onPress = function() props.navigation.push("detail") end }))
end
local function Detail(props)
  return ui.h("View", {},
    ui.h("Text", {}, "detail"),
    ui.h("Button", { title = "back", onPress = function() props.navigation.pop() end }))
end
ui.render(ui.h(ui.Navigator, { screens = { home = Home, detail = Detail }, initial = "home" }))
local function anyText(s)
  for _, id in ipairs(findAll("Text")) do
    if textOf(id) == s then return true end
  end
  return false
end
assert(anyText("home"), "navigator: home not shown")
for _, id in ipairs(findAll("Button")) do
  if views[id].props.title == "go" then
    _G.__MPF_EVENT_HANDLERS[id .. ":press"]()
  end
end
assert(anyText("detail"), "navigator: detail not shown after push")
for _, id in ipairs(findAll("Button")) do
  if views[id].props.title == "back" then
    _G.__MPF_EVENT_HANDLERS[id .. ":press"]()
  end
end
assert(anyText("home"), "navigator: home not shown after pop")
print("ok 5: navigator push/pop")

-- 6) animation tick drives onUpdate with easing
local last = nil
ui.animate({
  from = 0, to = 100, duration = 1000, easing = "linear",
  onUpdate = function(x) last = x end,
})
_G.__mpf_frame_tick(0)
assert(last == 0, "anim t0 wrong: " .. tostring(last))
_G.__mpf_frame_tick(500)
assert(last == 50, "anim t500 wrong: " .. tostring(last))
_G.__mpf_frame_tick(1500)
assert(last == 100, "anim end wrong: " .. tostring(last))
print("ok 6: animation timing")

assert(layouts > 0, "applyLayout never called")
print("ALL UI TESTS PASSED")
