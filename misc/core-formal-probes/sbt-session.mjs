// One sbt for many runs of the model check. A probe gives it a command, waits
// for the end of what it prints, and reads the answer from that text.
import {spawn} from 'node:child_process';

/**
 * The text that sbt prints, as a reader sees it. sbt colours its log lines
 * when the environment variable CI is set, as it is on GitHub: `[success]`
 * then arrives as `[`, a colour code, `success`, a colour code and `]`, and no
 * pattern for the plain text finds it. It also starts the first line after a
 * command with its prompt. Both are taken out of everything the probes read.
 */
export const plain = text => text
  .replace(/\u001b\[\?2004h>\.*/g, '')
  .replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, '');

/** The last lines of what sbt printed: what a reader needs when a check fails without a reason. */
export const lastLines = text => text.trimEnd().split('\n').slice(-20).join('\n');

/**
 * How `CheckCoreModels` says that the Scala code refused a fixed value of a
 * table, so that the check ended before it had compared every row. The check
 * prints this itself, and nothing else that ends a check counts as a catch:
 * a full memory or a file that is gone says nothing about the sources.
 */
export const stoppedLine = 'The check stopped before it compared every row';

/**
 * A line of what sbt says about a marker. Its complaint about a command that
 * does not exist goes over several lines. The first one ends the wait, and
 * the others arrive later, in front of the next answer.
 */
const ofMarker = line => /endOfRun\d+x\d+/.test(line) || /^\[error\]\s*\^?\s*$/.test(line);

/**
 * sbt in `directory`, reading its commands from a pipe. A new sbt for every
 * run loads the whole build again, which takes most of a machine for twenty
 * seconds. A session compiles only what changed.
 *
 * After each command sbt is given one that does not exist, and its complaint
 * about that name marks the end of the command's output.
 *
 * sbt runs in a process group of its own. So it ends together with every
 * process that it started, and a session that hangs leaves nothing behind.
 */
export function openSession(directory, tables, answerWithinMs) {
  let sbt;
  let output = '';
  let waiting = null;
  let runs = 0;

  const start = () => {
    const environment = {...process.env, SBT_NATIVE_CLIENT: 'false'};
    delete environment.JAVA_HOME;
    output = '';
    const child = spawn('sbt', ['--supershell=false', '-Dsbt.server.autostart=false'],
      {cwd: directory, env: environment, stdio: ['pipe', 'pipe', 'pipe'], detached: true});
    const take = chunk => {
      if (child !== sbt) return;
      output += chunk;
      waiting?.look();
    };
    child.stdout.setEncoding('utf8').on('data', take);
    child.stderr.setEncoding('utf8').on('data', take);
    child.on('exit', () => { if (child === sbt) waiting?.fail(new Error('sbt ended')); });
    child.on('error', error => { if (child === sbt) waiting?.fail(error); });
    child.stdin.on('error', () => {});
    sbt = child;
  };

  /** Resolves when a process has ended, or could not start. */
  const gone = child => new Promise(resolve => {
    if (child.exitCode !== null || child.signalCode !== null || child.pid === undefined) resolve();
    else child.once('exit', resolve).once('error', resolve);
  });

  /** Ends sbt and every process of its group at once, without waiting. */
  const killNow = (child = sbt) => {
    try {
      process.kill(-child.pid, 'SIGKILL');
    } catch {
      // The group has ended already, or sbt never started.
    }
  };

  /** Ends sbt: by its own `exit`, or at once. Resolves when it is gone, with whatever it started. */
  const stop = async (atOnce = false) => {
    const child = sbt;
    waiting = null;
    if (!atOnce) {
      child.stdin.end('exit\n');
      const timer = setTimeout(() => killNow(child), 5000);
      await gone(child);
      clearTimeout(timer);
    }
    killNow(child);
    await gone(child);
  };
  start();

  /** What sbt has printed since its last answer, without its lines about the markers. */
  const soFar = () => lastLines(plain(output).split('\n').filter(line => !ofMarker(line)).join('\n'));

  /**
   * Gives sbt one command. Returns what it printed, as a reader sees it. When
   * no answer came, it returns why, and the end of what sbt printed until
   * then: that shows where it stalled.
   */
  async function ask(command) {
    const marker = `endOfRun${++runs}x${process.pid}`;
    if (sbt.exitCode !== null || sbt.signalCode !== null) return {silent: 'sbt ended', end: soFar()};
    sbt.stdin.write(`${command}\n${marker}\n`);
    try {
      const printed = await new Promise((resolveRun, reject) => {
        const timer = setTimeout(() => reject(new Error(`no answer within ${answerWithinMs / 1000} s`)), answerWithinMs);
        const done = act => value => {
          clearTimeout(timer);
          waiting = null;
          act(value);
        };
        waiting = {
          look() {
            const seen = plain(output);
            const at = seen.indexOf(`Not a valid command: ${marker}`);
            if (at < 0) return;
            // What follows the line of the marker belongs to the next answer.
            const lineEnd = output.indexOf('\n', output.indexOf(marker));
            output = lineEnd < 0 ? '' : output.slice(lineEnd + 1);
            done(resolveRun)(seen.slice(0, at));
          },
          fail: done(reject),
        };
        waiting.look();
      });
      return {text: printed.split('\n').filter(line => !ofMarker(line)).join('\n')};
    } catch (error) {
      return {silent: error.message, end: soFar()};
    }
  }

  /**
   * Runs the model check once and says how it ended. `answered` is false when
   * sbt ended or stayed silent: that says nothing about the sources. sbt
   * splits a command at its spaces, so the tables are named from `directory`,
   * where it runs: a checkout may be in a directory with a space in its name.
   */
  async function check() {
    const {text, silent, end} = await ask(`core/Test/runMain spoonbill.core.formal.CheckCoreModels ${tables}`);
    if (silent) return {answered: false, silent, end};
    const lines = text.split('\n');
    const reports = lines.filter(line => / rows, \d+ problems$/.test(line));
    const differing = reports.filter(line => !line.endsWith(' 0 problems')).map(line => line.split(':')[0]);
    const compiles = !/\[error\].*(Compilation failed|compileIncremental)/.test(text);
    const stopped = lines.find(line => line.startsWith(`${stoppedLine}: `))?.slice(stoppedLine.length + 2);
    const passed = /The Scala code agrees with the Lean models/.test(text) && /\[success\]/.test(text);
    return {answered: true, passed, differing, compiles, stopped, end: lastLines(text)};
  }

  /**
   * Runs the unit tests of the core and says whether they all pass, or
   * `undefined` when no answer came. An `[error]` alone says nothing: the
   * summary of the test run does.
   */
  async function unitTests() {
    const {text, silent} = await ask('core/testFull');
    if (silent) return undefined;
    return /All tests passed/.test(text) && /Tests: succeeded \d+, failed 0,/.test(text) &&
      !/\*\*\* FAILED \*\*\*|Failed tests:|Compilation failed/.test(text);
  }

  /** A new sbt in place of one that ended or hangs. The old one is gone before the new one starts. */
  const again = async () => {
    await stop(true);
    start();
  };

  return {check, unitTests, stop, again, killNow};
}
