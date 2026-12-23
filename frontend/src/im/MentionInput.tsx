import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from "react";
import { Avatar, Input, Spin } from "antd";
import type { TextAreaRef } from "antd/es/input/TextArea";
import { api } from "../api";
import type { GroupDetail, GroupMember, Mention } from "./types";

type Query = { start: number; end: number; text: string };

/**
 * 文字修改后保留未被编辑的提及范围，移动后续范围的偏移。
 * 如果用户修改了 @昵称 中的任何文字，则取消该处提及，避免发送错误的人员提醒。
 * 光标位置参与差异计算，两个同名成员连续出现时也尽量使用实际修改的位置。
 */
export function updateMentionRanges(
  previous: string,
  next: string,
  mentions: Mention[],
  caret: number,
) {
  if (previous === next) return mentions;
  let start = 0;
  while (start < previous.length && start < caret && previous[start] === next[start]) start++;
  let oldEnd = previous.length;
  let newEnd = next.length;
  while (
    oldEnd > start &&
    newEnd > Math.max(start, caret) &&
    previous[oldEnd - 1] === next[newEnd - 1]
  ) {
    oldEnd--;
    newEnd--;
  }
  const delta = newEnd - oldEnd;
  return mentions.flatMap((mention) => {
    if (mention.end <= start) return [mention];
    if (mention.start >= oldEnd)
      return [{ ...mention, start: mention.start + delta, end: mention.end + delta }];
    return [];
  });
}

/** 已经选择过的 @昵称 不会再次触发选择器；支持中英文昵称及空格。 */
function mentionQuery(value: string, caret: number, mentions: Mention[]): Query | undefined {
  if (caret <= 0) return;
  const start = value.lastIndexOf("@", caret - 1);
  if (start < 0 || mentions.some((mention) => mention.start <= start && start < mention.end))
    return;
  const text = value.slice(start + 1, caret);
  if (text.includes("\n") || text.length > 80) return;
  // 不在普通邮箱地址内部自动展开群成员列表。
  if (start > 0 && /[A-Za-z0-9._%+-]/.test(value[start - 1])) return;
  return { start, end: caret, text };
}

/** 群聊输入 @ 后实时查询成员，使用明确的成员编号而不是昵称作为提醒目标。 */
export default function MentionInput({
  groupId,
  userId,
  value,
  mentions,
  inputRef,
  disabled,
  onChange,
  onSend,
}: {
  groupId?: number;
  userId: number;
  value: string;
  mentions: Mention[];
  inputRef: RefObject<TextAreaRef>;
  disabled: boolean;
  onChange: (text: string, mentions: Mention[]) => void;
  onSend: () => void;
}) {
  const [query, setQuery] = useState<Query>();
  const [members, setMembers] = useState<GroupMember[]>([]);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);
  const [selected, setSelected] = useState(0);
  const insertedCaret = useRef<number>();
  // 受控文字完成渲染后立即恢复光标位置，再允许下一次键盘输入。
  useLayoutEffect(() => {
    const caret = insertedCaret.current;
    if (caret === undefined) return;
    insertedCaret.current = undefined;
    inputRef.current?.focus();
    inputRef.current?.resizableTextArea?.textArea?.setSelectionRange(caret, caret);
  }, [value, inputRef]);
  const open = groupId !== undefined && query !== undefined && !disabled;

  // 每次打开选择器重新获取群成员，及时反映邀请、退出、改名和停用。
  useEffect(() => {
    if (!open || !groupId) return;
    let alive = true;
    setLoading(true);
    setFailed(false);
    setMembers([]);
    api<GroupDetail>(`/im/groups/${groupId}`)
      .then((group) => {
        if (alive) {
          const eligible = group.members.filter((member) => member.enabled && member.id !== userId);
          // 全体选项只向当前群主展示；发送接口还会再次校验群主身份。
          if (group.ownerId === userId)
            eligible.unshift({
              id: 0,
              name: "全体成员",
              avatar: null,
              enabled: true,
              online: false,
              role: "MEMBER",
            });
          setMembers(eligible);
        }
      })
      .catch(() => {
        if (alive) setFailed(true);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [open, groupId, userId]);

  const search = query?.text.toLocaleLowerCase() || "";
  const options = members.filter(
    (member) =>
      member.name.toLocaleLowerCase().includes(search) ||
      (member.id === 0 ? "all".includes(search) : String(member.id).includes(search)),
  );
  const index = Math.min(selected, Math.max(0, options.length - 1));

  useEffect(() => {
    setSelected(0);
  }, [search]);

  useEffect(() => {
    if (open)
      document
        .getElementById(`im-mention-option-${options[index]?.id}`)
        ?.scrollIntoView({ block: "nearest" });
  }, [open, index, options[index]?.id]);

  function inspect(next: string, start: number, end: number, ranges: Mention[]) {
    setQuery(groupId && start === end ? mentionQuery(next, start, ranges) : undefined);
  }

  function choose(member: GroupMember) {
    if (!query) return;
    const label = `@${member.name}`;
    const next = value.slice(0, query.start) + label + " " + value.slice(query.end);
    const caret = query.start + label.length + 1;
    if (next.length > 4000 || mentions.length >= 50) return;
    const ranges = updateMentionRanges(value, next, mentions, caret);
    ranges.push({ userId: member.id, start: query.start, end: query.start + label.length });
    insertedCaret.current = caret;
    onChange(
      next,
      ranges.sort((a, b) => a.start - b.start),
    );
    setQuery(undefined);
  }

  return (
    <div className="imMentionInput">
      {open && (
        <div
          className="imMentionPicker"
          role="listbox"
          aria-label="选择群成员"
          id="im-mention-options"
        >
          {loading ? (
            <div className="imMentionEmpty">
              <Spin size="small" /> 加载群成员
            </div>
          ) : failed ? (
            <div className="imMentionEmpty">群成员加载失败，请重新输入 @</div>
          ) : options.length ? (
            options.map((member, position) => (
              <button
                type="button"
                key={member.id}
                role="option"
                id={`im-mention-option-${member.id}`}
                aria-selected={position === index}
                className={`imMentionOption${position === index ? " imMentionOptionSelected" : ""}`}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => choose(member)}
              >
                <Avatar size={28} src={member.avatar || undefined}>
                  {Array.from(member.name)[0]}
                </Avatar>
                <span>{member.name}</span>
                {member.id === 0 && <small>群主专属</small>}
                {options.filter((candidate) => candidate.name === member.name).length > 1 && (
                  <small>成员 {member.id}</small>
                )}
              </button>
            ))
          ) : (
            <div className="imMentionEmpty">没有匹配的群成员</div>
          )}
        </div>
      )}
      <Input.TextArea
        ref={inputRef}
        aria-label="消息正文"
        aria-autocomplete={groupId ? "list" : undefined}
        aria-expanded={groupId ? open : undefined}
        aria-controls={open ? "im-mention-options" : undefined}
        aria-activedescendant={
          open && options[index] ? `im-mention-option-${options[index].id}` : undefined
        }
        autoSize={{ minRows: 3, maxRows: 6 }}
        value={value}
        maxLength={4000}
        disabled={disabled}
        placeholder={
          groupId
            ? "输入消息，输入 @ 提及群成员，Enter 发送"
            : "输入消息，Enter 发送，Shift + Enter 换行"
        }
        onChange={(event) => {
          const next = event.target.value;
          const ranges = updateMentionRanges(value, next, mentions, event.target.selectionStart);
          onChange(next, ranges);
          inspect(next, event.target.selectionStart, event.target.selectionEnd, ranges);
        }}
        onSelect={(event) => {
          const input = event.currentTarget;
          inspect(input.value, input.selectionStart, input.selectionEnd, mentions);
        }}
        onBlur={() => setQuery(undefined)}
        onKeyDown={(event) => {
          if (event.nativeEvent.isComposing) return;
          if (open && event.key === "Escape") {
            event.preventDefault();
            setQuery(undefined);
            return;
          }
          if (open && options.length && ["ArrowUp", "ArrowDown"].includes(event.key)) {
            event.preventDefault();
            setSelected(
              (index + (event.key === "ArrowUp" ? -1 : 1) + options.length) % options.length,
            );
            return;
          }
          if (event.key === "Enter" && !event.shiftKey) {
            event.preventDefault();
            if (open && options[index]) choose(options[index]);
            else {
              setQuery(undefined);
              onSend();
            }
          }
        }}
      />
    </div>
  );
}

/** 高亮服务端确认的提及，命中当前用户时以醒目的颜色标记。 */
export function MentionText({
  text,
  mentions,
  userId,
}: {
  text: string;
  mentions?: Mention[];
  userId: number;
}) {
  if (!mentions?.length) return <span className="imText">{text}</span>;
  const parts = [];
  let cursor = 0;
  for (const mention of mentions) {
    if (mention.start < cursor || mention.end > text.length || mention.end <= mention.start)
      continue;
    parts.push(text.slice(cursor, mention.start));
    parts.push(
      <span
        key={mention.start}
        className={`imMentionText${mention.userId === userId || mention.userId === 0 ? " imMentionMe" : ""}`}
      >
        {text.slice(mention.start, mention.end)}
      </span>,
    );
    cursor = mention.end;
  }
  parts.push(text.slice(cursor));
  return <span className="imText">{parts}</span>;
}
