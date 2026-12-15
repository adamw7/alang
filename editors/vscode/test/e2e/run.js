'use strict';
// Runs the end-to-end suite (suite.js) inside a real VS Code, downloaded into .vscode-test/, with the
// extension loaded from this folder and the real toolchain (../../bin/alang) behind it.
//
//   npm run test:e2e                          # the latest stable VS Code
//   ALANG_VSCODE_VERSION=1.80.0 npm run test:e2e   # the oldest the extension supports
//   ALANG_VSCODE_EXECUTABLE=/path/to/code npm run test:e2e   # a VS Code already here: nothing is downloaded
//
// On Linux without a display, run it under `xvfb-run -a`.
const cp = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { downloadAndUnzipVSCode, runTests } = require('@vscode/test-electron');

const extension = path.resolve(__dirname, '../..');
const repo = path.resolve(extension, '../..');
const real = path.join(repo, 'bin', 'alang');

// A download fails now and then for a moment (a reset connection, a DNS answer that does not connect:
// Node reports an AggregateError), so it is tried again after a pause before the run gives up.
const DOWNLOAD_ATTEMPTS = 4;

async function download(version) {
  for (let attempt = 1; ; attempt++) {
    try {
      return await downloadAndUnzipVSCode(version);
    } catch (err) {
      if (attempt >= DOWNLOAD_ATTEMPTS) throw err;
      const seconds = 5 * 2 ** (attempt - 1);
      console.error(`test:e2e: getting VS Code ${version} failed (${describe(err)}); trying again in ${seconds} s`);
      await new Promise((resolve) => setTimeout(resolve, seconds * 1000));
    }
  }
}

// An AggregateError's message is often empty: what went wrong is in the errors it holds.
function describe(err) {
  if (!err) return String(err);
  const inner = Array.isArray(err.errors) && err.errors.length
    ? ` (${err.errors.map((e) => (e && (e.code || e.message)) || String(e)).join(', ')})`
    : '';
  return `${err.message || err.name || err}${inner}`;
}

async function main() {
  if (process.platform === 'win32') {
    console.log('test:e2e: skipped on Windows (the toolchain wrapper is a shell script)');
    return;
  }
  // Build the toolchain now, so the first check inside VS Code is not a minute-long Maven build.
  cp.execFileSync(real, ['version'], { stdio: 'inherit' });

  // Fetch VS Code before anything else, so a download that fails is told apart from a test that fails.
  const version = process.env.ALANG_VSCODE_VERSION || 'stable';
  let vscodeExecutablePath = process.env.ALANG_VSCODE_EXECUTABLE;
  if (vscodeExecutablePath) {
    if (!fs.existsSync(vscodeExecutablePath)) {
      console.error(`test:e2e: ALANG_VSCODE_EXECUTABLE is ${vscodeExecutablePath}, which does not exist`);
      process.exit(1);
    }
  } else {
    try {
      vscodeExecutablePath = await download(version);
    } catch (err) {
      console.error([
        `test:e2e: could not get VS Code ${version} in ${DOWNLOAD_ATTEMPTS} attempts: ${describe(err)}`,
        '  It is downloaded from update.code.visualstudio.com and vscode.download.prss.microsoft.com into',
        '  .vscode-test/: allow those hosts, or set ALANG_VSCODE_EXECUTABLE to a VS Code that is already here.',
      ].join('\n'));
      process.exit(1);
    }
  }

  // A workspace of its own, whose settings point the extension at a wrapper around bin/alang: the wrapper
  // logs every call, and keeps what the terminal commands print, so the suite can see what ran.
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'alang-e2e-'));
  const workspace = path.join(root, 'workspace');
  const calls = path.join(root, 'calls');
  fs.mkdirSync(path.join(workspace, '.vscode'), { recursive: true });
  fs.mkdirSync(calls);
  // Everything typed into the terminals and everything they print, for a test whose command never ran: on Linux
  // the shell runs under util-linux `script`, which keeps the transcript (where there is none, the shell alone).
  const transcript = path.join(root, 'terminal.log');
  const linuxShell = process.platform === 'linux' && fs.existsSync('/usr/bin/script')
    ? { path: '/usr/bin/script', args: ['-q', '-f', '-a', '-c', '/bin/sh', transcript] }
    : { path: '/bin/sh' };
  const wrapper = path.join(root, 'alang');
  fs.writeFileSync(wrapper, [
    '#!/bin/sh',
    `REAL=${shQuote(real)}`,
    `CALLS=${shQuote(calls)}`,
    // Number each call: mkdir is atomic, so two checks running at once should never take the same number. Each
    // call's files are named by its process too (N-PID.args), so that even two calls that did take the same number
    // (as once a Run and the check its save started did, the Run then printing the check's JSON) cannot write
    // over each other's arguments and output.
    'n=0',
    'while ! mkdir "$CALLS/$n.lock" 2>/dev/null; do n=$((n + 1)); done',
    'id="$CALLS/$n-$$"',
    'printf "%s\\n%s\\n" "$PWD" "$*" > "$id.args"',
    '"$REAL" "$@" > "$id.tmp" 2> "$id.err"',
    'status=$?',
    'cat "$id.tmp"',
    'cat "$id.err" >&2',
    'printf "\\nexit %s\\n" "$status" >> "$id.tmp"',
    'mv "$id.tmp" "$id.out"',
    'exit $status',
    '',
  ].join('\n'), { mode: 0o755 });
  fs.writeFileSync(path.join(workspace, '.vscode', 'settings.json'), JSON.stringify({
    'alang.path': wrapper,
    'terminal.integrated.defaultProfile.linux': 'sh',
    'terminal.integrated.profiles.linux': { sh: linuxShell },
    'terminal.integrated.defaultProfile.osx': 'sh',
    'terminal.integrated.profiles.osx': { sh: { path: '/bin/sh' } },
    // Saving is the extension's job here: "Run saves the file first" checks that it does.
    'files.autoSave': 'off',
    'workbench.startupEditor': 'none',
    'extensions.ignoreRecommendations': true,
    'telemetry.telemetryLevel': 'off',
  }, null, 2));

  // What the suite wrote once every test had run: { tests, failed: [names] }.
  const result = path.join(root, 'result.json');
  let failed = false;
  try {
    await runTests({
      vscodeExecutablePath,
      extensionDevelopmentPath: extension,
      extensionTestsPath: path.join(__dirname, 'suite.js'),
      extensionTestsEnv: {
        ALANG_E2E_WORKSPACE: workspace, ALANG_E2E_CALLS: calls, ALANG_E2E_TRANSCRIPT: transcript, ALANG_E2E_RESULT: result,
      },
      launchArgs: [
        workspace,
        '--disable-extensions',
        '--disable-workspace-trust',
        '--skip-welcome',
        '--skip-release-notes',
        '--disable-gpu',
        '--user-data-dir', path.join(root, 'user-data'),
      ],
    });
  } catch (err) {
    console.error(err && err.message ? err.message : err);
    failed = !crashedAfterPassing(err, result);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
  process.exit(failed ? 1 : 0);
}

/**
 * Whether VS Code was killed by a signal after the suite had run every test and all had passed. Once, VS Code
 * 1.80.0 hung for minutes on its way out after all 17 tests had passed (its file watcher was killed) and then died of
 * a SIGSEGV. Its own crash is not a failure of the extension: it is reported as a warning on the run. A failed test, a
 * suite that did not finish, or VS Code exiting with an error code still fails the run.
 */
function crashedAfterPassing(err, result) {
  if (!err || !err.signal || !fs.existsSync(result)) return false;
  let report;
  try {
    report = JSON.parse(fs.readFileSync(result, 'utf8'));
  } catch {
    return false;
  }
  if (!(report.tests > 0) || !Array.isArray(report.failed) || report.failed.length > 0) return false;
  const message = `VS Code ${process.env.ALANG_VSCODE_VERSION || 'stable'} was killed by ${err.signal} after all `
    + `${report.tests} end-to-end tests had passed`;
  console.error(process.env.GITHUB_ACTIONS ? `::warning title=VS Code crashed on exit::${message}` : `warning: ${message}`);
  return true;
}

function shQuote(s) {
  return `'${s.replace(/'/g, "'\\''")}'`;
}

// Leave as soon as the run is over, rather than when nothing is left that could keep Node running: a download
// that @vscode/test-electron gave up on and tried again ("Error downloading, retrying ...: aborted") can leave
// the tar and gzip of its extraction running, holding their pipes open, and the job then waited for them until
// its time ran out, after every test had passed.
main().catch((err) => {
  console.error(err && err.stack ? err.stack : err);
  process.exit(1);
});
