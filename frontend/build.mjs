import { execFileSync } from 'node:child_process'
import { build } from 'vite'

// Run Node directly so Windows paths with spaces never pass through cmd.exe.
execFileSync(process.execPath, ['node_modules/vue-tsc/bin/vue-tsc.js', '--noEmit'], { stdio: 'inherit' })
const outDir = process.argv[2] ?? 'dist'
await build({ build: { outDir, emptyOutDir: false } })
