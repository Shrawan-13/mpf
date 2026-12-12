-- Rawkit: MPF's Android test app. Built in CI by downloading the mpf CLI
-- from GitHub Releases and running `mpf build android` (see
-- .github/workflows/build-rawkit-apk.yml). In dev-client builds the same
-- UI hot-reloads from `mpf dev` / `mpf server` — edit this file, save,
-- phone updates (state preserved).
local ui = require("mpf.ui")
local h = ui.h

local function App()
  local count, setCount = ui.useState(0)
  local name, setName = ui.useState("")
  local showModal, setShowModal = ui.useState(false)
  local boxX, setBoxX = ui.useState(0)

  return h("View", { style = { flex = 1, padding = 24, backgroundColor = "#FFFFFF" } },
    h("Text", { style = { fontSize = 28, fontWeight = "bold", marginBottom = 8 } },
      "Rawkit UI demo"),
    h("Text", { style = { fontSize = 18, marginBottom = 16 } },
      "Count: " .. count .. "  ·  typed: \"" .. name .. "\""),

    h(ui.Button, {
      title = "Increment",
      onPress = function() setCount(count + 1) end,
      style = { marginBottom = 12 },
    }),

    h("TextInput", {
      placeholder = "Type something...",
      value = name,
      onChangeText = function(t) setName(t) end,
      style = {
        borderWidth = 1, borderColor = "#CCCCCC", borderRadius = 8,
        padding = 12, marginBottom = 16,
      },
    }),

    h("View", {
      style = {
        width = 64, height = 64, marginLeft = boxX,
        backgroundColor = "#3ECF8E", borderRadius = 14, marginBottom = 16,
      },
    }),
    h(ui.Button, {
      title = "Animate the box",
      onPress = function()
        ui.timing(setBoxX, boxX, (boxX > 120 and 0 or 160), 600, "easeOutCubic")
      end,
      style = { marginBottom = 12 },
    }),

    h(ui.Button, {
      title = "Open modal",
      onPress = function() setShowModal(true) end,
    }),

    ui.Modal({
      visible = showModal,
      animationType = "slide",
      onRequestClose = function() setShowModal(false) end,
    },
      h("View", {
        style = {
          flex = 1, justifyContent = "center", alignItems = "center",
          backgroundColor = "#80000000",
        },
      },
        h("View", {
          style = { backgroundColor = "#FFFFFF", padding = 24, borderRadius = 16 },
        },
          h("Text", { style = { fontSize = 18, marginBottom = 12 } },
            "Hello from a Modal!"),
          h(ui.Button, {
            title = "Close",
            onPress = function() setShowModal(false) end,
          })))
    )
  )
end

return ui.render(h(App))
