// 提交前检查：仓库里的文件和提交记录有没有密钥、个人信息。有就列出来并以 1 退出。
// 自己要查的词写进 .scan-words（一行一个，不区分大小写，不提交）。
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(process.argv[2] || path.join(path.dirname(fileURLToPath(import.meta.url)), '..'));
const git = (...args) => execFileSync('git', ['-C', ROOT, ...args], { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });

const RULES = [
  ['私钥', /-----BEGIN [A-Z ]*PRIVATE KEY/],
  ['Anthropic 密钥', /sk-ant-[\w-]{16,}/],
  ['其他 sk- 密钥', /\bsk-[A-Za-z0-9]{20,}/],
  ['GitHub 令牌', /\b(gh[pousr]_[A-Za-z0-9]{30,}|github_pat_\w{20,})/],
  ['AWS 密钥', /\bAKIA[0-9A-Z]{16}\b/],
  ['Slack 令牌', /\bxox[abprs]-[\w-]{10,}/],
  ['Google 密钥', /\bAIza[\w-]{35}/],
  ['tailnet 密钥', /\b(tskey-[\w-]{10,}|hskey-[\w-]{10,})/],
  ['JWT', /\beyJ[\w-]{10,}\.eyJ[\w-]{10,}\.[\w-]{10,}/],
  ['写死的密码', /(password|passwd|secret|api_?key)["']?\s*[:=]\s*["'][^"'\s${}]{6,}["']/i],
  ['个人文件夹', /\/(Users|home)\/(?!demo\b)[a-z][\w.-]+/i],
  ['tailnet 或内网地址', /\b(100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])|192\.168|10\.\d{1,3})\.\d{1,3}\.\d{1,3}\b/],
  ['邮箱', /\b[\w.+-]+@(?!users\.noreply\.github\.com|noreply\.|example\.)[\w-]+\.(com|cn|net|org|io|me|dev)\b/i],
];
// 确认过没问题的
const ALLOWED = [
  /noreply@anthropic\.com/g,
  /100\.64\.0\.0\/10/g, // Tailscale 的公开网段
  /100\.101\.102\.5\b/g, /192\.168\.0\.(17|20)\b/g, // 测试里编的地址
  /\/home\/index\.html/g, // App 的首页文件
];
// 依赖清单里是公开的包名、维护者和校验值，只查上面的密钥规则的前几条和自己的词
const LOCKS = /(^|\/)(package-lock\.json|go\.sum)$/;

let words = [];
try {
  words = fs.readFileSync(path.join(ROOT, '.scan-words'), 'utf8').split('\n').map((line) => line.trim().toLowerCase()).filter(Boolean);
} catch { /* 没写 */ }

const found = [];
function check(where, text, rules = RULES) {
  text.split('\n').forEach((raw, index) => {
    const line = ALLOWED.reduce((value, rule) => value.replace(rule, ''), raw);
    for (const [label, rule] of rules) {
      const match = rule.exec(line);
      if (match) {
        found.push(`${where}:${index + 1}  ${label}：${match[0].slice(0, 60)}`);
      }
    }
    const lower = line.toLowerCase();
    for (const word of words) {
      if (lower.includes(word)) {
        found.push(`${where}:${index + 1}  自己的词：${word}`);
      }
    }
  });
}

// 已经跟踪的和还没提交的新文件（不含 .gitignore 忽略的）
const files = git('ls-files', '-z', '--cached', '--others', '--exclude-standard').split('\0').filter((file) => file && fs.existsSync(path.join(ROOT, file)));
for (const file of files) {
  check(file, file);
  // 图片按原始字节看，能查到里面的说明文字
  check(file, fs.readFileSync(path.join(ROOT, file), 'utf8'), LOCKS.test(file) ? RULES.slice(0, 9) : RULES);
}

// 历史里的每一行（包括后来删掉的）、提交者和说明
let commits = 0;
try {
  commits = Number(git('rev-list', '--all', '--count'));
} catch { /* 还没有提交 */ }
if (commits) {
  check('提交信息', git('log', '--all', '--format=%an <%ae>%n%cn <%ce>%n%B'));
  check('历史改动', git('log', '--all', '-p', '--no-color', '--format=', '--', '.', ':!package-lock.json', ':!*go.sum'));
}

console.log(`检查了 ${files.length} 个文件、${commits} 次提交，${RULES.length} 条规则，${words.length} 个自己的词。`);
if (found.length) {
  console.log(`发现 ${found.length} 处：\n${[...new Set(found)].join('\n')}`);
  process.exitCode = 1;
} else {
  console.log('没有发现密钥或个人信息。');
}
