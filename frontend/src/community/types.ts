/**
 * 社区笔记、成员、评论和分页等共享类型，以及北京时间展示工具。
 * 列表摘要与含正文的详情用途不同；revision 用于并发修改，游标用于稳定翻页。
 */
export type Member = {
  id: number;
  name: string;
  avatar: string | null;
  following?: boolean;
  followers?: number;
  followingCount?: number;
  posts?: number;
};
export type Post = {
  id: number;
  title: string;
  body?: string;
  /** 服务端从完整 Markdown 提取的列表信息，图片地址仍由原接口按当前权限读取。 */
  excerpt: string;
  previewImages: { src: string; alt: string }[];
  previewImageCount: number;
  hasCode: boolean;
  hasTable: boolean;
  tags: string[];
  visibility: "PRIVATE" | "PUBLIC";
  hidden: boolean;
  moderation_reason: string;
  revision: number;
  createdAt: string;
  publishedAt: string | null;
  updatedAt: string;
  author: Member;
  likes: number;
  favorites: number;
  comments: number;
  liked: boolean;
  favorited: boolean;
  following: boolean;
  mine: boolean;
};
export type PostPage = { items: Post[]; nextCursor: string; rankingRule?: string };
export type Comment = {
  id: number;
  author: Member;
  body: string;
  /** 评论附件保持原始选择顺序，历史文字评论返回空数组。 */
  images?: string[];
  /** 直接回复的评论编号及可见作者昵称；已删除或停用目标的昵称为空。 */
  replyTo?: { id: number; name: string | null };
  createdAt: string;
  mine: boolean;
};
export type Checkins = {
  month: string;
  days: number[];
  monthTotal: number;
  streak: number;
  signedToday: boolean;
  today: string;
  timezone: string;
  created?: boolean;
};
export const beijing = (time: string) =>
  new Date(time).toLocaleString("zh-CN", {
    timeZone: "Asia/Shanghai",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
