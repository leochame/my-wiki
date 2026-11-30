use std::{fs, path::Path};

use axum::http::StatusCode;
use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

use crate::{
    db::Database,
    vault::{atomic_write, index_single_file},
    ApiError,
};

pub const MILESTONES_REL_PATH: &str = "task/milestones.md";

#[derive(Clone, Debug, Serialize)]
pub struct MilestoneRecord {
    pub id: String,
    pub date: String,
    pub title: String,
    pub kind: String, // catalyst | risk | window | event
    pub tag: String,
    pub notes: String,
    pub days_until: i64,
    pub phase: String, // today | imminent | soon | upcoming | past
    pub file_path: String,
}

#[derive(Deserialize)]
pub struct CreateMilestoneRequest {
    pub date: String,
    pub title: String,
    #[serde(default = "default_kind")]
    pub kind: String,
    #[serde(default)]
    pub tag: String,
    #[serde(default)]
    pub notes: String,
}

fn default_kind() -> String {
    "event".into()
}

fn normalize_kind(raw: &str) -> String {
    match raw.trim().to_lowercase().as_str() {
        "catalyst" | "催化" => "catalyst".into(),
        "risk" | "warn" | "warning" | "预警" | "风险" => "risk".into(),
        "window" | "窗口" => "window".into(),
        _ => "event".into(),
    }
}

fn classify_phase(days_until: i64) -> String {
    if days_until < 0 {
        "past".into()
    } else if days_until == 0 {
        "today".into()
    } else if days_until <= 3 {
        "imminent".into()
    } else if days_until <= 14 {
        "soon".into()
    } else {
        "upcoming".into()
    }
}

pub fn parse_milestones_markdown(content: &str, today: NaiveDate) -> Vec<MilestoneRecord> {
    let mut out = Vec::new();
    let mut idx = 0usize;

    for raw_line in content.lines() {
        let trimmed = raw_line.trim();
        if !trimmed.starts_with('|') {
            continue;
        }
        let cells: Vec<&str> = trimmed
            .trim_matches('|')
            .split('|')
            .map(|c| c.trim())
            .collect();
        if cells.len() < 2 {
            continue;
        }
        let date_cell = cells[0].trim_matches('`').trim();
        // Skip header or separator rows
        if date_cell.is_empty()
            || date_cell == "日期"
            || date_cell.eq_ignore_ascii_case("date")
            || date_cell.chars().all(|c| c == '-' || c == ':')
        {
            continue;
        }
        let Ok(parsed_date) = NaiveDate::parse_from_str(date_cell, "%Y-%m-%d") else {
            continue;
        };

        let title = cells.get(1).copied().unwrap_or("").trim().to_string();
        if title.is_empty() {
            continue;
        }
        let kind = normalize_kind(cells.get(2).copied().unwrap_or("event").trim_matches('`'));
        let tag = cells
            .get(3)
            .copied()
            .unwrap_or("")
            .trim_matches('`')
            .trim()
            .to_string();
        let notes = cells.get(4).copied().unwrap_or("").trim().to_string();

        idx += 1;
        let days_until = (parsed_date - today).num_days();
        let phase = classify_phase(days_until);

        out.push(MilestoneRecord {
            id: format!("M-{idx:03}"),
            date: parsed_date.format("%Y-%m-%d").to_string(),
            title,
            kind,
            tag,
            notes,
            days_until,
            phase,
            file_path: MILESTONES_REL_PATH.into(),
        });
    }

    out.sort_by(|a, b| a.date.cmp(&b.date).then_with(|| a.id.cmp(&b.id)));
    out
}

pub fn load_milestones(vault_root: &Path, today: NaiveDate) -> Vec<MilestoneRecord> {
    let path = vault_root.join(MILESTONES_REL_PATH);
    let Ok(raw) = fs::read_to_string(&path) else {
        return Vec::new();
    };
    parse_milestones_markdown(&raw, today)
}

pub async fn append_milestone(
    vault_root: &Path,
    db: &Database,
    req: CreateMilestoneRequest,
    today: NaiveDate,
) -> Result<MilestoneRecord, ApiError> {
    let date_str = req.date.trim().to_string();
    let parsed_date = NaiveDate::parse_from_str(&date_str, "%Y-%m-%d").map_err(|_| {
        ApiError(
            StatusCode::BAD_REQUEST,
            "日期格式必须为 YYYY-MM-DD".into(),
        )
    })?;
    let title = req.title.trim().replace('|', "｜").replace('\n', " ");
    if title.is_empty() {
        return Err(ApiError(StatusCode::BAD_REQUEST, "标题不能为空".into()));
    }
    let kind = normalize_kind(&req.kind);
    let tag = req.tag.trim().replace('|', "｜").replace('\n', " ");
    let notes = req.notes.trim().replace('|', "｜").replace('\n', " ");

    let abs = vault_root.join(MILESTONES_REL_PATH);
    let mut existing = if abs.exists() {
        fs::read_to_string(&abs).map_err(|e| {
            ApiError(
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("读取 {MILESTONES_REL_PATH} 失败: {e}"),
            )
        })?
    } else {
        "---\ntitle: 重要时间点（非任务）\ntags: [milestones, key-dates]\n---\n\n# 重要时间点（非任务）\n\n| 日期 | 标题 | 类型 | 标签 | 说明 |\n| --- | --- | --- | --- | --- |\n"
            .to_string()
    };

    if !existing.ends_with('\n') {
        existing.push('\n');
    }
    existing.push_str(&format!(
        "| {} | {} | {} | {} | {} |\n",
        parsed_date.format("%Y-%m-%d"),
        title,
        kind,
        tag,
        notes
    ));

    atomic_write(&abs, &existing)?;
    let _ = index_single_file(vault_root, db, MILESTONES_REL_PATH).await;

    let all = parse_milestones_markdown(&existing, today);
    let days_until = (parsed_date - today).num_days();
    let created = all
        .into_iter()
        .rev()
        .find(|m| m.date == date_str && m.title == title)
        .unwrap_or(MilestoneRecord {
            id: "M-NEW".into(),
            date: parsed_date.format("%Y-%m-%d").to_string(),
            title,
            kind,
            tag,
            notes,
            days_until,
            phase: classify_phase(days_until),
            file_path: MILESTONES_REL_PATH.into(),
        });
    Ok(created)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_milestones_and_computes_countdown_phases() {
        let md = r#"
# 重要时间点
| 日期 | 标题 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- | --- |
| 2026-11-25 | 今日事件 | event | DEMO | 今天发生 |
| 2026-11-27 | 临近预警 | risk | ANT | 两天后 |
| 2026-12-05 | 14天内窗口 | window | ANT | 十天后 |
| 2026-12-14 | 静默期结束 | catalyst | ANT | 十九天后 |
| 2026-11-20 | 已过去 | event | OLD | 五天前 |
"#;
        let today = NaiveDate::from_ymd_opt(2026, 11, 25).unwrap();
        let items = parse_milestones_markdown(md, today);
        assert_eq!(items.len(), 5);
        assert_eq!(items[0].phase, "past");
        assert_eq!(items[0].days_until, -5);
        assert_eq!(items[1].phase, "today");
        assert_eq!(items[1].days_until, 0);
        assert_eq!(items[2].phase, "imminent");
        assert_eq!(items[2].days_until, 2);
        assert_eq!(items[2].kind, "risk");
        assert_eq!(items[3].phase, "soon");
        assert_eq!(items[3].days_until, 10);
        assert_eq!(items[4].phase, "upcoming");
        assert_eq!(items[4].days_until, 19);
        assert_eq!(items[4].kind, "catalyst");
    }
}
