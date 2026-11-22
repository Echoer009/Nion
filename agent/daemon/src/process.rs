//! 进程相关：在 PATH 里找命令、Windows 的 `.cmd` shim、整棵进程树清理。
//!
//! agent 常常是 `npx …` 这样的包装命令，它会再起子进程；只杀直接子进程会留下孤儿，
//! 所以 Unix 上用独立进程组 + `killpg`，Windows 上用 `taskkill /T /F`。

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use tokio::process::{Child, Command};

/// 当前平台的可执行文件后缀（Windows 用 PATHEXT）。
#[cfg(windows)]
fn pathext() -> Vec<String> {
    std::env::var("PATHEXT")
        .unwrap_or_else(|_| ".COM;.EXE;.BAT;.CMD".to_string())
        .split(';')
        .filter(|s| !s.is_empty())
        .map(|s| s.to_ascii_lowercase())
        .collect()
}

/// 非 Windows 上没有 PATHEXT 概念。
#[cfg(not(windows))]
fn pathext() -> Vec<String> {
    Vec::new()
}

/// 把命令名解析成真实路径：含路径分隔符就直接检查，否则按 PATH（Windows 还要按 PATHEXT）查找。
pub fn resolve_program(name: &str) -> Option<PathBuf> {
    find_in_path(name, &std::env::var_os("PATH")?)
}

/// 在给定的 PATH 串里找命令（agent 识别用临时 PATH 做测试，所以路径来源显式传入）。
pub fn find_in_path(name: &str, path: &std::ffi::OsStr) -> Option<PathBuf> {
    let looks_like_path = name.contains('/') || (cfg!(windows) && name.contains('\\'));
    if looks_like_path {
        let p = PathBuf::from(name);
        return if p.is_file() { Some(p) } else { None };
    }
    let exts = pathext();
    for dir in std::env::split_paths(path) {
        let direct = dir.join(name);
        if direct.is_file() {
            return Some(direct);
        }
        for ext in &exts {
            let candidate = dir.join(format!("{name}{ext}"));
            if candidate.is_file() {
                return Some(candidate);
            }
            let upper = dir.join(format!("{name}{}", ext.to_ascii_uppercase()));
            if upper.is_file() {
                return Some(upper);
            }
        }
    }
    None
}

/// 构造启动 agent 的命令：Unix 上放进独立进程组，Windows 上把 `.cmd`/`.bat` shim 交给 `cmd /C`。
pub fn build_command(
    program: &str,
    args: &[String],
    env: &BTreeMap<String, String>,
    cwd: &Path,
) -> Command {
    let resolved = resolve_program(program);
    let mut cmd = if cfg!(windows) && is_script(&resolved) {
        // CreateProcess 不能直接执行 .cmd/.bat，必须经 cmd.exe。
        let mut c = Command::new("cmd");
        c.arg("/C").arg(resolved.as_ref().unwrap());
        c
    } else {
        Command::new(resolved.as_deref().unwrap_or_else(|| Path::new(program)))
    };
    cmd.args(args);
    cmd.current_dir(cwd);
    for (k, v) in env {
        cmd.env(k, v);
    }
    #[cfg(windows)]
    {
        // 不弹控制台窗口（daemon 可能由计划任务拉起）。
        cmd.creation_flags(0x0800_0000);
    }
    #[cfg(unix)]
    {
        // 独立进程组，之后可以整组 kill。
        unsafe {
            cmd.pre_exec(|| {
                libc::setsid();
                Ok(())
            });
        }
    }
    cmd.stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(false);
    cmd
}

/// Windows 上判断解析结果是不是需要 `cmd /C` 的脚本。
fn is_script(resolved: &Option<PathBuf>) -> bool {
    resolved
        .as_ref()
        .and_then(|p| p.extension().map(|e| e.to_string_lossy().to_ascii_lowercase()))
        .map(|ext| ext == "cmd" || ext == "bat")
        .unwrap_or(false)
}

/// 结束整棵进程树。Unix 杀进程组，Windows 用 `taskkill /T`。
pub fn kill_tree(child: &mut Child) {
    let pid = child.id();
    #[cfg(unix)]
    {
        if let Some(pid) = pid {
            // setsid 之后 pid 就是进程组号。
            unsafe {
                libc::kill(-(pid as i32), libc::SIGKILL);
            }
        }
    }
    #[cfg(windows)]
    {
        if let Some(pid) = pid {
            let _ = std::process::Command::new("taskkill")
                .arg("/PID")
                .arg(pid.to_string())
                .args(["/T", "/F"])
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .status();
        }
    }
    #[cfg(not(any(unix, windows)))]
    {
        let _ = pid;
    }
    // 兜底：直接杀子进程（进程组已不存在时 killpg 会失败）。
    let _ = child.start_kill();
}

/// 校验 Worker 的工作目录：必须存在、可规范化，并且落在某个 root 之下。
pub fn validate_cwd(cwd: &str, roots: &[String]) -> Result<PathBuf> {
    let target = Path::new(cwd);
    if !target.is_dir() {
        anyhow::bail!("工作目录不存在：{cwd}");
    }
    let canon = target
        .canonicalize()
        .with_context(|| format!("工作目录无法解析：{cwd}"))?;
    for root in roots {
        let Ok(root_canon) = Path::new(root).canonicalize() else { continue };
        if canon.starts_with(&root_canon) {
            return Ok(canon);
        }
    }
    anyhow::bail!("工作目录不在允许的 roots 之下：{cwd}");
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 越界的 cwd 必须被拒，roots 内的必须放行（这是 Worker 的边界检查）。
    #[test]
    fn cwd_must_live_under_roots() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_string_lossy().into_owned();
        let inside = dir.path().join("proj");
        std::fs::create_dir(&inside).unwrap();
        assert!(validate_cwd(&inside.to_string_lossy(), std::slice::from_ref(&root)).is_ok());

        let outside = tempfile::tempdir().unwrap();
        let err = validate_cwd(&outside.path().to_string_lossy(), &[root]).unwrap_err();
        assert!(err.to_string().contains("roots"), "{err}");

        let missing = dir.path().join("nope");
        assert!(validate_cwd(&missing.to_string_lossy(), &[dir.path().to_string_lossy().into_owned()]).is_err());
    }

    /// PATH 里能找到 sh（Unix）/ cmd（Windows），找不到的名字必须返回 None。
    #[test]
    fn resolves_program_from_path() {
        let name = if cfg!(windows) { "cmd" } else { "sh" };
        assert!(resolve_program(name).is_some());
        assert!(resolve_program("definitely-not-a-real-binary-xyz").is_none());
    }
}
