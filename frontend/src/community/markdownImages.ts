import type {Image, Parent, PhrasingContent, Root, RootContent} from "mdast";

/** Only these small, explicit dimensions become CSS. Height always stays auto. */
export function communityImageWidth(value:unknown):string|undefined {
  if(typeof value!=="string"&&typeof value!=="number")return;
  const width=String(value).trim();
  if(/^\d{1,3}(?:\.\d{1,2})?%$/.test(width)){
    const percent=Number(width.slice(0,-1));
    if(percent>0&&percent<=100)return `${percent}%`;
  }
  if(/^\d{1,4}(?:px)?$/i.test(width)){
    const pixels=Number(width.replace(/px$/i,""));
    if(pixels>=1&&pixels<=4096)return `${pixels}px`;
  }
}

function imageTag(tag:string):Image|undefined {
  // Parse only an img's attributes as text. Never insert untrusted HTML into a DOM.
  const attributes=tag.replace(/^<img\b/i,"").replace(/\/?\s*>$/,"");
  const token=/\s+([^\s"'<>/=]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/gy;
  const values=new Map<string,string>();let offset=0;
  while(offset<attributes.length){
    if(!attributes.slice(offset).trim())break;
    token.lastIndex=offset;const match=token.exec(attributes);
    if(!match)return;
    const name=match[1].toLowerCase();
    if(!values.has(name))values.set(name,match[2]??match[3]??match[4]??"");
    offset=token.lastIndex;
  }
  const width=communityImageWidth(values.get("width"));
  return {type:"image",url:values.get("src")||"",alt:values.get("alt")||"笔记图片",
    ...(width?{data:{hProperties:{width}}}:{})};
}

/** A narrow HTML extension: standalone/inline img tags become ordinary Markdown
 * images. All other HTML keeps react-markdown's existing skipHtml behavior.
 * Event handlers, style, srcset, height and other attributes are never forwarded.
 */
export default function remarkCommunityImages(){
  return (tree:Root)=>{
    function visit(parent:Parent){
      parent.children=parent.children.flatMap<RootContent>(child=>{
        if("children" in child)visit(child);
        if(child.type!=="html")return [child];
        const tags=child.value.match(/<img\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi);
        if(!tags||child.value.replace(/<img\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi,"").trim())return [child];
        const images=tags.map(imageTag);
        if(images.some(image=>!image))return [child];
        const children:PhrasingContent[]=images.flatMap((image,i)=>i?[{type:"text",value:" "},image!]:[image!]);
        return [parent.type==="root"||parent.type==="blockquote"||parent.type==="listItem"
          ?{type:"paragraph" as const,children}:children].flat();
      });
    }
    visit(tree);
  };
}
