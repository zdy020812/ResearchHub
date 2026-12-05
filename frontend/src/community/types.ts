export type Member={id:number;name:string;avatar:string|null;following?:boolean;followers?:number;followingCount?:number;posts?:number};
export type Post={id:number;title:string;body?:string;excerpt:string;tags:string[];visibility:"PRIVATE"|"PUBLIC";hidden:boolean;moderation_reason:string;revision:number;createdAt:string;publishedAt:string|null;updatedAt:string;author:Member;likes:number;favorites:number;comments:number;liked:boolean;favorited:boolean;following:boolean;mine:boolean};
export type PostPage={items:Post[];nextCursor:string;rankingRule?:string};
export type Comment={id:number;author:Member;body:string;createdAt:string;mine:boolean};
export type Checkins={month:string;days:number[];monthTotal:number;streak:number;signedToday:boolean;today:string;timezone:string;created?:boolean};
export const beijing=(time:string)=>new Date(time).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",hour12:false});
