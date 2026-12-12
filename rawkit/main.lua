-- Rawkit: the test app for MPF's Android implementation.
-- Built in CI by downloading the mpf CLI from GitHub Releases and running
-- `mpf build android` (see .github/workflows/build-rawkit-apk.yml).
--
-- Step 1 contract: the entry chunk returns a string; the host displays it.
print("rawkit: LuaJIT runtime is alive")

return [[
Rawkit — MPF Android test app

If you can read this, the whole chain works:
  GitHub Actions  ->  mpf CLI (from Releases)  ->  Gradle APK
  ->  LuaJIT on Android  ->  this text.

Next up: real UI primitives (View/Text/Button) rendered from Lua.
]]
