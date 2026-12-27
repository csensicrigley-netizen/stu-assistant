import { useId, useState, type CSSProperties } from "react";
import { motion, useReducedMotion } from "motion/react";
import { Icon, type IconName } from "./Icon";
import { onRadioKey } from "./Segmented";
import { PILL } from "../lib/motion";
import { BIG_SECTIONS, PERIODS } from "../lib/sections";
import { PALETTE_OPTIONS } from "../lib/useTheme";
import { completeBurst } from "../lib/finish";
import "../styles/landing-gallery.css";

type WeekFilter = "w9" | "w10" | "exam";
type CampusTab = "bus" | "charger";

const WEEK_TABS: readonly { key: WeekFilter; label: string }[] = [
  { key: "w9", label: "第 9 周" },
  { key: "w10", label: "第 10 周" },
  { key: "exam", label: "考试周" },
];

interface SpectrumSlot {
  title: string;
  room: string;
  tone: "rose" | "sky" | "mint" | "violet" | "amber";

}

interface DayColumn {
  day: string;
  am: SpectrumSlot | null;
  pm: SpectrumSlot | null;
}

const WEEK_SCHEDULES: Record<WeekFilter, readonly DayColumn[]> = {
  w9: [
    {
      day: "周一",
      am: { title: "数据结构与算法", room: "C304", tone: "rose" },
      pm: { title: "大学英语写作", room: "B108", tone: "sky" },
    },
    {
      day: "周二",
      am: { title: "概率论与统计", room: "A305", tone: "mint" },
      pm: { title: "信息可视化", room: "C412", tone: "violet" },
    },
    {
      day: "周三",
      am: null,
      pm: { title: "人机交互设计", room: "工坊202", tone: "amber" },
    },
    {
      day: "周四",
      am: { title: "前端工程实践", room: "数媒508", tone: "sky" },
      pm: { title: "现代设计史", room: "文澜阶三", tone: "rose" },
    },
    {
      day: "周五",
      am: { title: "数据库原理", room: "C208", tone: "mint" },
      pm: null,
    },
  ],
  w10: [
    {
      day: "周一",
      am: { title: "数据结构与算法", room: "C304", tone: "rose" },
      pm: null,
    },
    {
      day: "周二",
      am: { title: "概率论与统计", room: "A305", tone: "mint" },
      pm: { title: "信息可视化", room: "C412", tone: "violet" },
    },
    {
      day: "周三",
      am: { title: "产品原型工坊", room: "创客301", tone: "sky" },
      pm: { title: "人机交互设计", room: "工坊202", tone: "amber" },
    },
    {
      day: "周四",
      am: null,
      pm: { title: "跨学科研讨课", room: "研讨105", tone: "rose" },
    },
    {
      day: "周五",
      am: { title: "体育与健康", room: "综合馆", tone: "mint" },
      pm: { title: "项目复盘组会", room: "C208", tone: "violet" },
    },
  ],
  exam: [
    {
      day: "周一",
      am: { title: "数据结构期末", room: "C304·028座", tone: "violet" },
      pm: null,
    },
    {
      day: "周二",
      am: null,
      pm: null,
    },
    {
      day: "周三",
      am: { title: "概率统计闭卷", room: "A305·106座", tone: "mint" },
      pm: null,
    },
    {
      day: "周四",
      am: null,
      pm: { title: "数据库考试", room: "C208·015座", tone: "amber" },
    },
    {
      day: "周五",
      am: { title: "交互项目答辩", room: "工坊202", tone: "rose" },
      pm: null,
    },
  ],
};

interface DemoTask {
  id: string;
  title: string;
  source: string;
  due: string;
}

const DEMO_TASKS: readonly DemoTask[] = [
  {
    id: "t1",
    title: "数据结构与算法 · 二叉树遍历实验",
    source: "MySTU",
    due: "今天 23:59",
  },
  {
    id: "t2",
    title: "概率论与数理统计 · 第 10 周随堂测验",
    source: "雨课堂",
    due: "3 天内",
  },
  {
    id: "t3",
    title: "人机交互设计 · 校园导览交互草图",
    source: "MySTU",
    due: "3 天内",
  },
];

interface CampusLiveRow {
  icon: IconName;
  title: string;
  sub: string;
  tag: string;
  strong: boolean;
}

const CAMPUS_ROWS: Record<CampusTab, readonly CampusLiveRow[]> = {
  bus: [
    {
      icon: "bus",
      title: "39路 · 汕大正门站",
      sub: "开往东厦客运站 · 距校门 2 站",
      tag: "4 分钟到站",
      strong: true,
    },
    {
      icon: "bus",
      title: "K3 快线 · 汕大正门站",
      sub: "直达汕头高铁站 · 准点运行",
      tag: "11 分钟",
      strong: false,
    },
    {
      icon: "bus",
      title: "181B · 跨校区专线",
      sub: "桑浦山校区 ↔ 东海岸校区",
      tag: "18:30 发车",
      strong: false,
    },
  ],
  charger: [
    {
      icon: "bolt",
      title: "思源书院 · 东侧车棚桩",
      sub: "02、05、08 等插座可用",
      tag: "空闲 6 / 10 口",
      strong: true,
    },
    {
      icon: "bolt",
      title: "图书馆 · 北侧非机动车区",
      sub: "01 / 04 / 07 / 09 号插座可用",
      tag: "空闲 4 / 10 口",
      strong: false,
    },
    {
      icon: "info",
      title: "敬一书院 · 架空层桩点",
      sub: "信号未上报，不计入可用插座数",
      tag: "设备离线",
      strong: false,
    },
  ],
};


function Choices({ name, labels, index, onChange }: {
  name: string; labels: readonly string[]; index: number; onChange: (i: number) => void;
}) {
  const id = useId();
  const reduced = useReducedMotion();
  return (
    <div className="ld-choices" role="radiogroup" aria-label={name} onKeyDown={onRadioKey}>
      {labels.map((label, i) =>
        <button key={label} type="button" role="radio" aria-checked={i===index}
          tabIndex={i===index ? 0 : -1} onClick={() => onChange(i)}>
          {i===index && <motion.span className="ld-choice-bg" layoutId={id} transition={reduced ? {duration:0} : PILL} />}
          {label}
        </button>
      )}
    </div>
  );
}

function WeekExample() {
  const [week, setWeek] = useState(1);
  const columns = WEEK_SCHEDULES[WEEK_TABS[week].key];
  return <>
    <Choices name="切换示例周次" labels={WEEK_TABS.map(item => item.label)} index={week} onChange={setWeek} />
    <div className="ld-week-table ld-change" key={week}>
      {columns.map(column =>
        <div key={column.day}>
          <b>{column.day}</b>
          {([column.am, column.pm]).map((slot, i) =>
            <div key={i} data-tone={slot?.tone}>
              {slot && <>{slot.title}<small>{slot.room}</small></>}
            </div>
          )}
        </div>
      )}
    </div>
  </>;
}

function TaskExample() {
  const [done, setDone] = useState(["t3"]);
  return <>
    <div className="ld-detail"><b>近期作业</b><span aria-live="polite">已完成 {done.length} / {DEMO_TASKS.length}</span></div>
    {DEMO_TASKS.map(task => {
      const checked = done.includes(task.id);
      return <button key={task.id} className="ld-task" type="button" aria-pressed={checked}
        onClick={e => {
          if (!checked) completeBurst(e.currentTarget.firstElementChild as HTMLElement);
          setDone(checked ? done.filter(id => id !== task.id) : [...done, task.id]);
        }}>
        <span>{checked && <Icon name="check" size={16} strokeWidth={2.5}/>}</span>
        <span><b>{task.title}</b><small>{task.source} · {task.due}截止</small></span>
      </button>;
    })}
    <div className="ld-note">勾选仅在本页生效，不会向学校提交作业。</div>
  </>;
}

function CampusExample() {
  const [kind, setKind] = useState(0);
  return <>
    <Choices name="切换校园服务" labels={["公交到站", "充电桩"]} index={kind} onChange={setKind}/>
    <div key={kind} className="ld-change">
      {CAMPUS_ROWS[kind ? "charger" : "bus"].map(row =>
        <div className="ld-detail" key={row.title}>
          <div><b>{row.title}</b><small>{row.sub}</small></div>
          <span>{row.tag}</span>
        </div>
      )}
    </div>
    <div className="ld-note">示例数据。实际到站和空闲情况以查询结果为准。</div>
  </>;
}

function TimeExample() {
  const [index, setIndex] = useState(1);
  const active = BIG_SECTIONS[index];
  return <>
    <Choices name="选择大节" labels={["一","二","三","四","五"]} index={index} onChange={setIndex}/>
    <div className="ld-ruler" aria-hidden="true">
      {BIG_SECTIONS.map((item,i) => (
        <span key={item.id} data-on={i===index} style={{
          left: (item.startMin-480)/835*100 + "%", width: item.duration/835*100 + "%",
        }}/>
      ))}
    </div>
    <div className="ld-change" key={index}>
      <div className="ld-detail"><b>{active.name}</b><span>{active.duration} 分钟</span></div>
      {PERIODS.filter(period => period.big===active.id).map(period =>
        <div className="ld-detail" key={period.index}>
          第 {period.code} 节 <time>{period.start} – {period.end}</time>
        </div>
      )}
    </div>
  </>;
}

const features = [
  { label: "课表", title: "哪天能睡个懒觉？", text: "切换教学周，早八和空堂一眼就能看清。支持汕大本部、医学院教务同步，也可以导入 CSV 或直接粘贴课表。", panel: WeekExample },
  { label: "学业", title: "先做最急的那份。", text: "把 MySTU 和雨课堂的作业按截止时间排好。到了期末，还能查考场、看座号，估算加权绩点。", panel: TaskExample },
  { label: "校园", title: "公交还有几站到？", text: "出门前查查桑浦山校区的公交，也能看看哪儿还有空闲充电口、图书馆几点开门。", panel: CampusExample },
  { label: "作息", title: "午休，留足 85 分钟。", text: "从早上八点到晚上九点五十五，13 节课按汕大作息分成五大节。点选大节，查看每节课的上下课时间。", panel: TimeExample },
];

function Features() {
  const [index, setIndex] = useState(0);
  const current = features[index];
  return (
    <section id="features" className="ld-wrap ld-chapter" aria-labelledby="ld-features-title">
      <h2 id="ld-features-title">从早八，到晚课。</h2>
      <div className="ld-feature">
        <div className="ld-feature-info">
          <Choices name="选择功能" labels={features.map(f => f.label)} index={index} onChange={setIndex}/>
          <div className="ld-change" key={index}>
            <h3>{current.title}</h3>
            <p>{current.text}</p>
          </div>
        </div>
        <div className="ld-sample" role="group" aria-label={current.label + "示例"}>
          {features.map(({panel: Panel, label}, i) =>
            <div key={label} hidden={i!==index} className="ld-change"><Panel /></div>
          )}
        </div>
      </div>
    </section>
  );
}

function Appearance() {
  const [color, setColor] = useState(1);
  const [size, setSize] = useState(1);
  const palette = PALETTE_OPTIONS[color];
  return (
    <section id="theming" className="ld-wrap ld-chapter ld-appearance" aria-labelledby="ld-look-title">
      <div className="ld-appearance-info">
        <h2 id="ld-look-title">你的课表，<br/>你的颜色。</h2>
        <p>试试六种校园配色和四档字号。<br/>预览只在这里生效。</p>
        <div className="ld-palette" role="radiogroup" aria-label="选择校园色系" onKeyDown={onRadioKey}>
          {PALETTE_OPTIONS.map((option,i) =>
            <button key={option.key} type="button" role="radio" aria-label={option.label} title={option.label}
              tabIndex={color===i ? 0 : -1} aria-checked={color===i} onClick={() => setColor(i)}>
              <span style={{backgroundColor: option.swatchBrand}} />
            </button>
          )}
        </div>
        <Choices name="选择卡片字号" labels={["S","M","L","XL"]} index={size} onChange={setSize} />
      </div>
      <div className="ld-canvas" style={{"--ld-tint":palette.swatchBrand, "--ld-sheet":palette.swatchPaper} as CSSProperties}>
        <div className="ld-hills" key={color}/>
        <div className="ld-ticket" data-size={size}>
          <div><Icon name="today" size={17}/>{palette.label} · {palette.subtitle}</div>
          <b>数据结构与算法</b>
          <span>10:00 – 12:35　致知楼 C304</span>
        </div>
      </div>
    </section>
  );
}

export function LandingGallery() {
  return <>
    <Features />
    <Appearance />
    <section id="privacy" className="ld-wrap ld-chapter ld-privacy" aria-labelledby="ld-privacy-title">
      <Icon name="shield" size={54} strokeWidth={1.5} />
      <h2 id="ld-privacy-title">学校密码，存在哪？</h2>
      <div>
        <div>
          <h3>Android 版</h3>
          <p>手机直接连接学校系统，无需注册助手账号。学号、密码、会话和课表加密保存在本机。</p>
        </div>
        <div>
          <h3>网页版</h3>
          <p>服务器代你完成学校认证，密码仅在认证时经内存使用。服务器保留可撤销的会话，浏览器和服务器都不保存学校密码。</p>
        </div>
      </div>
      <p>两端都只读取学校数据，不代签到、不交作业、不缴费。</p>
    </section>
  </>;
}
