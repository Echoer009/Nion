//! ACP `elicitation/create`（`mode:"form"`，扁平 JSON Schema）与手机提问（协议 §7.3、§8.3）的互转。
//!
//! 正方向：schema 属性 → `worker.ask` 的题目；反方向：手机的回答 → `{"action":"accept","content":{…}}` 的 content。
//! 各 agent 的字段命名不同（Claude 转接器 `question_<n>` + `question_<n>_custom`、omp `q<n>` + `q<n>__other`、
//! opencode `<key>` + `<key>_custom`），统一按“伴生字段后缀”识别，不按 agent 特判。

use nion_agent_protocol::{AskAnswer, AskOption, AskQuestion};
use serde_json::{Map, Value};

/// 伴生字段的后缀：值不是独立题目，而是对应题目的 `custom`。
const COMPANION_SUFFIXES: [&str; 2] = ["_custom", "__other"];

/// 把 elicitation 的 schema 归一成题目列表。
pub fn questions(schema: &Value, message: &str) -> Vec<AskQuestion> {
    let Some(props) = schema.get("properties").and_then(Value::as_object) else {
        return Vec::new();
    };
    let mut names: Vec<&String> = props.keys().collect();
    names.sort_by_key(|name| natural_key(name));

    let mut out = Vec::new();
    for name in names {
        if is_companion(props, name) {
            continue;
        }
        let prop = &props[name];
        out.push(AskQuestion {
            id: name.clone(),
            question: text_of(prop).unwrap_or_else(|| message.to_string()),
            options: options_of(prop),
            multi: is_multi(prop),
            recommended: recommended_of(prop),
        });
    }
    out
}

/// 把手机的回答填回 elicitation 的 `content`（键是 schema 属性名）。
///
/// - 单选：选中的 label 换成 schema 里的值；手打的字写进伴生字段（没有伴生字段就写进属性本身）。
/// - 多选：选中的 label 换成值数组；手打的字写进伴生字段（没有就追加进数组）。
/// - 布尔：`是` / `否` → true / false。
/// - 纯文本：`custom` 写进属性；数字题按数字解析（解析不了就把原文发过去，让 agent 自己校验）。
pub fn content(schema: &Value, answers: &[AskAnswer]) -> Value {
    let Some(props) = schema.get("properties").and_then(Value::as_object) else {
        return Value::Object(Map::new());
    };
    let mut out = Map::new();
    for answer in answers {
        let Some(prop) = props.get(&answer.id) else { continue };
        let custom = answer.custom.as_deref().filter(|c| !c.trim().is_empty());
        match prop.get("type").and_then(Value::as_str) {
            Some("array") => {
                let values: Vec<Value> = answer
                    .selected
                    .iter()
                    .map(|label| label_value(prop, label))
                    .collect();
                if !values.is_empty() {
                    out.insert(answer.id.clone(), Value::Array(values));
                }
                if let Some(custom) = custom {
                    match companion_of(props, &answer.id) {
                        Some(field) => {
                            out.insert(field.to_string(), Value::String(custom.to_string()));
                        }
                        None => append_to_array(&mut out, &answer.id, Value::String(custom.to_string())),
                    }
                }
            }
            Some("boolean") => {
                if let Some(label) = answer.selected.first() {
                    out.insert(answer.id.clone(), Value::Bool(label == "是"));
                }
                if let Some(custom) = custom {
                    if let Some(field) = companion_of(props, &answer.id) {
                        out.insert(field.to_string(), Value::String(custom.to_string()));
                    }
                }
            }
            Some("number") | Some("integer") => {
                if let Some(custom) = custom {
                    let text = custom.trim();
                    let value = match text.parse::<i64>() {
                        Ok(n) => Value::Number(n.into()),
                        Err(_) => match text.parse::<f64>() {
                            Ok(n) => serde_json::Number::from_f64(n).map(Value::Number).unwrap_or(Value::Null),
                            Err(_) => Value::String(text.to_string()),
                        },
                    };
                    out.insert(answer.id.clone(), value);
                }
            }
            _ if options_of(prop).is_empty() => {
                if let Some(custom) = custom {
                    out.insert(answer.id.clone(), Value::String(custom.to_string()));
                }
            }
            _ => {
                if let Some(label) = answer.selected.first() {
                    out.insert(answer.id.clone(), label_value(prop, label));
                }
                if let Some(custom) = custom {
                    let field = companion_of(props, &answer.id).unwrap_or(&answer.id);
                    out.insert(field.to_string(), Value::String(custom.to_string()));
                }
            }
        }
    }
    Value::Object(out)
}

/// 把值追加进 content 里的同名数组（数组题没有伴生字段时）。
fn append_to_array(out: &mut Map<String, Value>, id: &str, value: Value) {
    match out.get_mut(id) {
        Some(Value::Array(items)) => items.push(value),
        _ => {
            out.insert(id.to_string(), Value::Array(vec![value]));
        }
    }
}

/// 题目文字：`title` → `description`（再没有就用整个请求的 `message`）。
fn text_of(prop: &Value) -> Option<String> {
    prop.get("title")
        .and_then(Value::as_str)
        .or_else(|| prop.get("description").and_then(Value::as_str))
        .map(str::to_string)
}

/// 属性的选项：`enum` 值、`oneOf` / `anyOf` 的 `{const,title}`，数组题看 `items`；
/// 布尔题固定给「是 / 否」两项（schema 里没有 enum）。
fn options_of(prop: &Value) -> Vec<AskOption> {
    if prop.get("type").and_then(Value::as_str) == Some("boolean") {
        return ["是", "否"]
            .iter()
            .map(|label| AskOption { label: label.to_string(), description: None })
            .collect();
    }
    option_values(prop).iter().map(|v| AskOption { label: label_of(v), description: None }).collect()
}

/// 是否多选题（`type:"array"`）。
fn is_multi(prop: &Value) -> bool {
    prop.get("type").and_then(Value::as_str) == Some("array")
}

/// 取选项条目：`enum` 的值本身，或 `oneOf` / `anyOf` 的 `{const,title}` 对象。
/// 保留对象是为了既能显示 `title` 又能写回 `const`。
fn option_values(prop: &Value) -> Vec<Value> {
    let source = if is_multi(prop) { prop.get("items").unwrap_or(&Value::Null) } else { prop };
    if let Some(values) = source.get("enum").and_then(Value::as_array) {
        return values.clone();
    }
    for key in ["oneOf", "anyOf"] {
        if let Some(values) = source.get(key).and_then(Value::as_array) {
            return values.iter().filter(|v| v.get("const").is_some()).cloned().collect();
        }
    }
    Vec::new()
}

/// 选项真正写回 schema 的值：`oneOf` 的对象取 `const`，其余取自身。
fn value_of(entry: &Value) -> Value {
    entry.get("const").cloned().unwrap_or_else(|| entry.clone())
}

/// 推荐项的下标：`default` 对应选项的位置（布尔题 true→是、false→否）。
fn recommended_of(prop: &Value) -> Option<usize> {
    let default = prop.get("default")?;
    if prop.get("type").and_then(Value::as_str) == Some("boolean") {
        return Some(if default.as_bool()? { 0 } else { 1 });
    }
    option_values(prop)
        .iter()
        .position(|v| value_of(v) == *default || label_of(v) == label_of(default))
}

/// 选项显示文字：带 `title` 的对象取 title，否则取值本身。
fn label_of(value: &Value) -> String {
    value
        .get("title")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| match value {
            Value::String(s) => s.clone(),
            other => other.to_string(),
        })
}

/// label 对应的 schema 值：选项表里同文字的值；找不到就原样把文字发过去（agent 改了 schema 时也不算丢答案）。
fn label_value(prop: &Value, label: &str) -> Value {
    option_values(prop)
        .into_iter()
        .find(|v| label_of(v) == label)
        .map(|v| value_of(&v))
        .unwrap_or_else(|| Value::String(label.to_string()))
}

/// 这个属性是不是别的题目的伴生字段（`<k>_custom` / `<k>__other`，且 `<k>` 是同一层里的属性）。
fn is_companion(props: &Map<String, Value>, name: &str) -> bool {
    COMPANION_SUFFIXES.iter().any(|suffix| {
        name.strip_suffix(suffix).is_some_and(|base| !base.is_empty() && props.contains_key(base))
    })
}

/// 找出某个属性的伴生字段（`<k>_custom` / `<k>__other`），返回它的名字。
fn companion_of<'a>(props: &'a Map<String, Value>, name: &str) -> Option<&'a str> {
    for suffix in COMPANION_SUFFIXES {
        let candidate = format!("{name}{suffix}");
        if let Some((key, _)) = props.get_key_value(&candidate) {
            return Some(key.as_str());
        }
    }
    None
}

/// 名字里的数字自然排序：`q2` 排在 `q10` 前面（按字母排会把问题顺序弄乱）。
fn natural_key(name: &str) -> (String, u64, String) {
    let split = name.len()
        - name
            .chars()
            .rev()
            .take_while(|c| c.is_ascii_digit())
            .map(char::len_utf8)
            .sum::<usize>();
    let (prefix, digits) = name.split_at(split);
    (prefix.to_string(), digits.parse().unwrap_or(0), name.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// 造一个回答。
    fn answer(id: &str, selected: &[&str], custom: Option<&str>) -> AskAnswer {
        AskAnswer {
            id: id.to_string(),
            selected: selected.iter().map(|s| s.to_string()).collect(),
            custom: custom.map(str::to_string),
        }
    }

    /// omp 的形状：`q1` 单选 + `q1__other` 自定义 + `q2` 纯文本；多题顺序按数字。
    #[test]
    fn omp_shape_maps_both_ways() {
        let schema = json!({
            "type": "object",
            "properties": {
                "q1": {"type": "string", "title": "用哪个方案", "enum": ["方案甲", "方案乙"], "default": "方案乙"},
                "q1__other": {"type": "string", "title": "其他（自己填）"},
                "q2": {"type": "string", "title": "补充说明", "description": "可以留空"},
            }
        });

        let questions = questions(&schema, "整个请求的 message");
        assert_eq!(questions.len(), 2, "伴生字段不能单独成题：{questions:?}");
        assert_eq!(questions[0].id, "q1");
        assert_eq!(questions[0].question, "用哪个方案");
        assert_eq!(questions[0].options.len(), 2);
        assert_eq!(questions[0].options[0].label, "方案甲");
        assert!(!questions[0].multi);
        assert_eq!(questions[0].recommended, Some(1), "recommended 取 default 的下标");
        assert_eq!(questions[1].id, "q2");
        assert_eq!(questions[1].question, "补充说明", "没有 title 时取 description");
        assert!(questions[1].options.is_empty(), "纯文本题没有选项");

        let filled = content(
            &schema,
            &[answer("q1", &[], Some("方案丙")), answer("q2", &[], Some("随便"))],
        );
        assert_eq!(filled, json!({"q1__other": "方案丙", "q2": "随便"}));

        let filled = content(&schema, &[answer("q1", &["方案甲"], None)]);
        assert_eq!(filled, json!({"q1": "方案甲"}));
    }

    /// Claude 转接器的形状：`question_<n>` + `question_<n>_custom`，选项是 `oneOf[{const,title}]`，
    /// 题面缺 title 时用整个请求的 message。
    #[test]
    fn claude_adapter_shape_maps_both_ways() {
        let schema = json!({
            "type": "object",
            "properties": {
                "question_1": {
                    "type": "string",
                    "oneOf": [
                        {"const": "opt_a", "title": "先改测试"},
                        {"const": "opt_b", "title": "先改实现"},
                        {"const": "opt_c", "title": "先写文档"}
                    ],
                    "default": "opt_b"
                },
                "question_1_custom": {"type": "string", "description": "或者自己说"},
                "question_2": {"type": "string", "description": "还需要什么？"}
            }
        });

        let questions = questions(&schema, "请确认接下来的顺序");
        assert_eq!(questions.len(), 2);
        assert_eq!(questions[0].id, "question_1");
        assert_eq!(questions[0].question, "请确认接下来的顺序", "没有 title/description 时用 message");
        let labels: Vec<&str> = questions[0].options.iter().map(|o| o.label.as_str()).collect();
        assert_eq!(labels, vec!["先改测试", "先改实现", "先写文档"]);
        assert_eq!(questions[0].recommended, Some(1), "default 是 opt_b");
        assert_eq!(questions[1].id, "question_2");
        assert_eq!(questions[1].question, "还需要什么？");

        let filled = content(&schema, &[answer("question_1", &["先写文档"], None)]);
        assert_eq!(filled, json!({"question_1": "opt_c"}), "label 要换回 schema 里的值");

        let filled = content(&schema, &[answer("question_1", &[], Some("先跑一遍测试"))]);
        assert_eq!(filled, json!({"question_1_custom": "先跑一遍测试"}));
    }

    /// opencode 的形状：多选（`items.enum`）+ `<key>_custom`，还有布尔题和数字题。
    #[test]
    fn opencode_shape_maps_both_ways() {
        let schema = json!({
            "type": "object",
            "properties": {
                "question": {"type": "string", "title": "要改哪些文件", "enum": ["a.rs", "b.rs"]},
                "question_custom": {"type": "string", "title": "其他文件"},
                "scope": {
                    "type": "array",
                    "title": "范围",
                    "items": {"type": "string", "enum": ["core", "daemon", "app"]}
                },
                "scope_custom": {"type": "string", "title": "其他范围"},
                "confirm": {"type": "boolean", "title": "确认执行？", "default": true},
                "retries": {"type": "number", "title": "重试几次"}
            }
        });

        let questions = questions(&schema, "message");
        let ids: Vec<&str> = questions.iter().map(|q| q.id.as_str()).collect();
        assert_eq!(ids, vec!["confirm", "question", "retries", "scope"], "伴生字段不单独成题");
        let confirm = &questions[0];
        assert_eq!(confirm.options.len(), 2, "布尔题固定是 / 否两项");
        assert_eq!(confirm.options[0].label, "是");
        assert_eq!(confirm.options[1].label, "否");
        assert_eq!(confirm.recommended, Some(0), "default=true 推荐是");
        let scope = questions.iter().find(|q| q.id == "scope").unwrap();
        assert!(scope.multi);
        assert_eq!(scope.options.len(), 3);
        let retries = questions.iter().find(|q| q.id == "retries").unwrap();
        assert!(retries.options.is_empty(), "数字题是纯文本题");

        let filled = content(
            &schema,
            &[
                answer("scope", &["core", "app"], Some("tools")),
                answer("confirm", &["否"], None),
                answer("retries", &[], Some("3")),
                answer("question", &["b.rs"], None),
            ],
        );
        assert_eq!(
            filled,
            json!({
                "scope": ["core", "app"],
                "scope_custom": "tools",
                "confirm": false,
                "retries": 3,
                "question": "b.rs"
            })
        );
    }

    /// 多选题没有伴生字段时，手打的字追加进数组；没回答的题不出现在 content 里。
    #[test]
    fn unanswered_questions_are_left_out() {
        let schema = json!({
            "type": "object",
            "properties": {
                "picks": {"type": "array", "title": "选", "items": {"enum": ["x", "y"]}},
                "note": {"type": "string", "title": "备注"}
            }
        });
        assert_eq!(content(&schema, &[answer("picks", &[], None), answer("note", &[], None)]), json!({}));
        assert_eq!(
            content(&schema, &[answer("picks", &["x"], Some("z"))]),
            json!({"picks": ["x", "z"]})
        );
        // 手机自己编了 schema 里没有的题号：直接忽略，不能污染 content。
        assert_eq!(content(&schema, &[answer("nope", &[], Some("x"))]), json!({}));
    }

    /// 十题以上的题号必须按数字排序（`q2` 在 `q10` 前面），否则手机上顺序会乱。
    #[test]
    fn question_order_is_natural() {
        let mut props = Map::new();
        for n in [10, 2, 1] {
            props.insert(format!("q{n}"), json!({"type": "string", "title": format!("第 {n} 题")}));
        }
        let schema = json!({"type": "object", "properties": props});
        let ids: Vec<String> = questions(&schema, "m").into_iter().map(|q| q.id).collect();
        assert_eq!(ids, vec!["q1", "q2", "q10"]);
    }
}
