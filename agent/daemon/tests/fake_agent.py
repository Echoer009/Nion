#!/usr/bin/env python3
"""假 ACP agent：nion-daemon Worker 测试用，行为由第一个参数决定。

模式：
  ok          一轮对话，agent 文本分两次碎片
  tools       thought / tool_call / tool_call_update / plan / agent 文本
  permission  发一次 session/request_permission，等应答后回到一轮对话
  hang        prompt 后发一块文本，等 session/cancel 才结束这一轮
  crash       prompt 时往 stderr 写一行并 exit 3
  load        同 ok，但 initialize 声明 loadSession=true 并接受 session/load
  slow        同 ok，但先睡 0.4 秒（给测试留出“排队一条消息”的窗口）
  child       prompt 时再起一个长命子进程并把 pid 写进 GRANDCHILD_PID_FILE（测进程树清理）
  ask         prompt 时发 elicitation/create 向用户提问，收到回答后把 action/content 回显
  segments    文字 / 工具 / 文字，再接带 messageId 的两段文字（测轨迹分段）
  images      声明 promptCapabilities.image=true，把收到的 prompt 块摘要回显
  plain       不声明图片能力，同样回显 prompt 块摘要（测落盘路径）
  sessions    同 load，另外声明 sessionCapabilities.list：session/list 分两页返回（一条在 cwd 下、
              一条在 roots 之外），session/load 先重放一段历史（user / agent / 工具）再回应
"""

import json
import os
import subprocess
import sys
import time

MODE = sys.argv[1] if len(sys.argv) > 1 else "ok"
SESSION = "s1"


def send(obj):
    """写一行 JSON 到 stdout。"""
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def chunk(kind, text, message_id=None):
    """发一个 session/update 通知（文本碎片）；message_id 对应 ACP 可选的 messageId。"""
    update = {"sessionUpdate": kind, "content": {"type": "text", "text": text}}
    if message_id is not None:
        update["messageId"] = message_id
    send(
        {
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {"sessionId": SESSION, "update": update},
        }
    )


def tool_call(call_id, title, status):
    """发一个 tool_call 通知。"""
    send(
        {
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": SESSION,
                "update": {"sessionUpdate": "tool_call", "toolCallId": call_id, "title": title, "status": status},
            },
        }
    )


def prompt_id(request):
    """取 prompt 请求的 id。"""
    return request["id"]


def prompt_summary(request):
    """把 prompt 的每个内容块压成一行摘要：`text:...` / `image:<mime>:<base64 长度>`。"""
    parts = []
    for part in request.get("params", {}).get("prompt") or []:
        if part.get("type") == "image":
            parts.append("image:%s:%d" % (part.get("mimeType"), len(part.get("data") or "")))
        else:
            parts.append("text:" + (part.get("text") or ""))
    chunk("agent_message_chunk", " | ".join(parts))
    send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "end_turn"}})


def handle_prompt(request):
    """按模式模拟一轮 prompt。"""
    if MODE == "crash":
        sys.stderr.write("boom: 磁盘炸了\n")
        sys.stderr.flush()
        sys.exit(3)

    if MODE in ("images", "plain"):
        prompt_summary(request)
        return

    if MODE == "slow":
        time.sleep(0.4)

    if MODE in ("ok", "load", "slow"):
        chunk("agent_message_chunk", "你")
        chunk("agent_message_chunk", "好，我是假 agent")
        send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "end_turn"}})
        return

    if MODE == "tools":
        chunk("agent_thought_chunk", "先想想")
        send(
            {
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": SESSION,
                    "update": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": "c1",
                        "title": "读文件",
                        "kind": "read",
                        "status": "in_progress",
                    },
                },
            }
        )
        send(
            {
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": SESSION,
                    "update": {
                        "sessionUpdate": "tool_call_update",
                        "toolCallId": "c1",
                        "status": "completed",
                    },
                },
            }
        )
        send(
            {
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": SESSION,
                    "update": {
                        "sessionUpdate": "plan",
                        "entries": [
                            {"content": "看代码", "status": "completed"},
                            {"content": "改代码", "status": "in_progress"},
                        ],
                    },
                },
            }
        )
        chunk("agent_message_chunk", "做完了")
        send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "end_turn"}})
        return

    if MODE == "segments":
        # 没带 messageId：文字 → 工具 → 文字，工具后的文字要另起一段
        chunk("agent_message_chunk", "我先看看")
        tool_call("c1", "读文件", "completed")
        chunk("agent_message_chunk", "看完了")
        # 带 messageId：同一个 id 拼成一段，换了 id 就是新的一段
        chunk("agent_message_chunk", "甲", "m1")
        chunk("agent_message_chunk", "甲续", "m1")
        chunk("agent_message_chunk", "乙", "m2")
        send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "end_turn"}})
        return

    if MODE == "ask":
        send(
            {
                "jsonrpc": "2.0",
                "id": 901,
                "method": "elicitation/create",
                "params": {
                    "sessionId": SESSION,
                    "mode": "form",
                    "message": "agent 想确认几个问题",
                    "requestedSchema": {
                        "type": "object",
                        "properties": {
                            "q1": {
                                "type": "string",
                                "title": "用哪个方案",
                                "enum": ["方案甲", "方案乙"],
                                "default": "方案甲",
                            },
                            "q1__other": {"type": "string", "title": "其他（自己填）"},
                            "q2": {"type": "string", "title": "补充说明"},
                        },
                    },
                },
            }
        )
        while True:
            line = sys.stdin.readline()
            if not line:
                sys.exit(0)
            msg = json.loads(line)
            if msg.get("id") == 901 and "method" not in msg:
                outcome = msg.get("result") or {}
                action = outcome.get("action")
                content = outcome.get("content") or {}
                chunk(
                    "agent_message_chunk",
                    "action=%s content=%s"
                    % (action, json.dumps(content, ensure_ascii=False, sort_keys=True)),
                )
                reason = "cancelled" if action == "cancel" else "end_turn"
                send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": reason}})
                return

    if MODE == "permission":
        send(
            {
                "jsonrpc": "2.0",
                "id": 900,
                "method": "session/request_permission",
                "params": {
                    "sessionId": SESSION,
                    "toolCall": {"toolCallId": "c1", "title": "执行 rm -rf", "kind": "execute"},
                    "options": [
                        {"optionId": "allow_once", "name": "允许一次", "kind": "allow_once"},
                        {"optionId": "reject_once", "name": "拒绝", "kind": "reject_once"},
                    ],
                },
            }
        )
        while True:
            line = sys.stdin.readline()
            if not line:
                sys.exit(0)
            msg = json.loads(line)
            if msg.get("id") == 900 and "method" not in msg:
                outcome = (msg.get("result") or {}).get("outcome") or {}
                chunk("agent_message_chunk", "outcome=%s option=%s" % (outcome.get("outcome"), outcome.get("optionId")))
                send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "end_turn"}})
                return

    if MODE == "child":
        # 模拟 npx 这种“命令再起子进程”的 agent。
        grandchild = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
        with open(os.environ["GRANDCHILD_PID_FILE"], "w") as f:
            f.write(str(grandchild.pid))
        chunk("agent_message_chunk", "子进程已起")
        while True:
            line = sys.stdin.readline()
            if not line:
                sys.exit(0)

    if MODE == "hang":
        chunk("agent_message_chunk", "开始")
        while True:
            line = sys.stdin.readline()
            if not line:
                sys.exit(0)
            msg = json.loads(line)
            if msg.get("method") == "session/cancel":
                send({"jsonrpc": "2.0", "id": prompt_id(request), "result": {"stopReason": "cancelled"}})
                return


def main():
    """主循环：逐行读 JSON-RPC 请求。"""
    while True:
        line = sys.stdin.readline()
        if not line:
            return
        line = line.strip()
        if not line:
            continue
        msg = json.loads(line)
        method = msg.get("method")
        if method == "initialize":
            send(
                {
                    "jsonrpc": "2.0",
                    "id": msg["id"],
                    "result": {
                        "protocolVersion": 1,
                        "agentCapabilities": {
                            "loadSession": MODE in ("load", "sessions"),
                            "sessionCapabilities": {"list": {}} if MODE == "sessions" else {},
                            "promptCapabilities": {"image": MODE == "images"},
                        },
                        "agentInfo": {"name": "fake", "version": "0.0.1"},
                    },
                }
            )
        elif method == "session/list":
            # 第一页：本目录下的会话；第二页：roots 之外的会话（daemon 应该滤掉）
            if (msg.get("params") or {}).get("cursor") is None:
                result = {
                    "sessions": [
                        {"sessionId": "old1", "cwd": os.getcwd(), "title": "旧会话",
                         "updatedAt": "2026-11-20T08:00:00Z"},
                    ],
                    "nextCursor": "p2",
                }
            else:
                result = {"sessions": [{"sessionId": "far", "cwd": "/definitely/outside/roots"}]}
            send({"jsonrpc": "2.0", "id": msg["id"], "result": result})
        elif method == "session/load":
            if MODE == "sessions":
                # ACP：回应 session/load 之前把历史整段重放
                chunk("user_message_chunk", "之前的问题")
                chunk("agent_message_chunk", "之前的回答")
                tool_call("c1", "读文件", "completed")
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"sessionId": SESSION}})
        elif method == "session/new":
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"sessionId": SESSION}})
        elif method == "session/prompt":
            handle_prompt(msg)
        elif msg.get("id") is not None:
            send(
                {
                    "jsonrpc": "2.0",
                    "id": msg["id"],
                    "error": {"code": -32601, "message": "fake agent 不支持 " + str(method)},
                }
            )


if __name__ == "__main__":
    main()
