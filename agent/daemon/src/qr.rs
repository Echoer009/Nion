//! 二维码渲染：终端（黑白块）与网页（SVG）。
//!
//! 终端用 ANSI 背景色画方点而不是 `█`：手机扫白底黑码最可靠，而终端主题有深有浅，
//! 自己指定黑白就不会出现反色扫不出的情况。

use anyhow::{Context, Result};
use qrcode::types::Color;
use qrcode::QrCode;

/// 二维码四周留白的模块数（扫码器需要安静区）。
const QUIET_ZONE: usize = 2;

/// 生成终端里能直接扫的二维码文本（每行末尾复位颜色）。
pub fn terminal(text: &str) -> Result<String> {
    let matrix = matrix(text)?;
    let mut out = String::new();
    for row in &matrix {
        for dark in row {
            // 两个空格配上黑白背景，视觉上就是一个近似正方的模块。
            out.push_str(if *dark { "\x1b[40m  " } else { "\x1b[47m  " });
        }
        out.push_str("\x1b[0m\n");
    }
    Ok(out)
}

/// 生成 SVG 二维码（本地配对页直接内联，不引外部资源）。
pub fn svg(text: &str) -> Result<String> {
    let code = QrCode::new(text.as_bytes()).context("生成二维码失败")?;
    Ok(code
        .render::<qrcode::render::svg::Color>()
        .min_dimensions(240, 240)
        .quiet_zone(true)
        .build())
}

/// 把二维码转成“黑 / 白”布尔矩阵，含安静区。
fn matrix(text: &str) -> Result<Vec<Vec<bool>>> {
    let code = QrCode::new(text.as_bytes()).context("生成二维码失败")?;
    let width = code.width();
    let colors = code.to_colors();
    let side = width + QUIET_ZONE * 2;
    let mut out = vec![vec![false; side]; side];
    for y in 0..width {
        for x in 0..width {
            out[y + QUIET_ZONE][x + QUIET_ZONE] = colors[y * width + x] == Color::Dark;
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 终端二维码与 SVG 都要能生成，且终端图形是正方形、带复位序列。
    #[test]
    fn renders_terminal_and_svg() {
        let link = "nion://pair?r=https%3A%2F%2Fechonion.org%2Fagent&p=p_abc&k=KEY&s=SECRET";
        let art = terminal(link).unwrap();
        let lines: Vec<&str> = art.lines().collect();
        assert!(lines.len() > 20, "二维码太小：{} 行", lines.len());
        // 每个模块两个空格 + 复位，行尾有复位与换行。
        for line in &lines {
            assert!(line.ends_with("\x1b[0m"), "每行都要复位颜色");
            assert_eq!(line.matches("\x1b[4").count(), lines.len(), "每行模块数必须一致");
        }
        let svg = svg(link).unwrap();
        assert!(svg.contains("<svg xmlns="), "{svg}");
        assert!(svg.contains("</svg>"));
    }
}
