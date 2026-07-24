# KKPHIM and Vietnamese extensions: TDD evidence

Date: 2026-07-21

## RED

The focused unit-test task failed at `compileStableStandardDebugUnitTestKotlin` because the tests referenced the intentionally missing production boundaries:

- `KKPhimDetailParser`
- `RepositoryCatalog`
- `PluginCompatibilityPolicy`

No production behavior had been changed at this point.

## GREEN

Command:

```powershell
.\gradlew.bat :app:testStableStandardDebugUnitTest `
  --tests 'com.lagradost.cloudstream3.hs.providers.KKPhimDetailParserTest' `
  --tests 'com.lagradost.cloudstream3.plugins.RepositoryCompatibilityTest' `
  -x :app:processStableStandardDebugGoogleServices `
  --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' --console=plain
```

Result: `BUILD SUCCESSFUL`; 8 tests, 0 failures, 0 errors.

Covered behavior:

- Legacy and v1 KKPHIM detail schemas.
- Empty/unplayable episode filtering.
- Movie versus TV-series CloudStream response contracts.
- Multiple language/server sources for a single movie.
- Legacy repository migration and canonical deduplication.
- Strict scoping of the legacy CloudStream identity compatibility context.

## Broader verification

- Full `:app:testStableStandardDebugUnitTest`: `BUILD SUCCESSFUL`.
- `:app:assembleStableStandardRelease`: `BUILD SUCCESSFUL`, including R8, resource optimization, and signing validation.
- Live repository validation: all 9 declared `.cs3` artifacts returned HTTP 200 and matched both declared size and SHA-256.
