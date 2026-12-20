const drawings = {
  queue: <>
    <path className="dim" d="M0 105h80V72h24v33h17V47h40v58h16V30h56v75h27V66h23v39h24V53h38v52h15V68h20v37h60"/>
    <path d="M28 127h405 M146 122V45h116v77m-97 0V70h77v52m-38-52v52M175 80h57"/>
    <path className="accent" d="M193 23h7v-7h9v7h7v9h-7v7h-9v-7h-7Z"/>
    <g transform="translate(246 59)"><path fill="var(--drawing-fill)" d="M0 51V9Q0 3 6 3h78v10h32l21 25v19h-10a13 13 0 0 0-26 0H42a13 13 0 0 0-26 0H3Z"/>
    <path d="M84 13v41m6-34h23l12 16H90Z M0 42h84"/><path className="accent" d="M32 19h7v-7h10v7h7v10h-7v7H39v-7h-7Z"/><circle cx="29" cy="57" r="10"/><circle cx="114" cy="57" r="10"/><path className="red light" d="M67 0h18" strokeWidth="7"/><path className="blue light second" d="M89 0h15" strokeWidth="7"/></g>
    <path className="flow" d="M20 101h100l5-8 8 21 8-31 7 18h90"/>
  </>,
  boxes: <>
    <path className="dim" d="M4 134 196 24l202 110M24 141 196 43l178 98M66 141l130-76 142 76"/>
    <path d="M121 50 216 10l114 47v41l-101 42-108-46ZM121 50l108 45 101-38M229 95v45M172 30l106 46v42M273 34l-97 41v41"/>
    <path className="accent" d="m173 32 42-18 50 21-42 17Z"/>
    <g transform="translate(342 61)"><path d="M0 21v42M0 50h70v13M0 42h70V26H26v16M14 35a7 7 0 1 0 0-14 7 7 0 1 0 0 14"/><path className="accent" d="M48 3v15M40 10h16"/></g>
    <path className="flow" d="M4 91h70l47-39 108 43 101-38"/>
    <circle className="light accent" cx="121" cy="52" r="5"/><circle className="light accent second" cx="229" cy="95" r="5"/>
  </>,
  news: <>
    <circle cx="305" cy="75" r="54" className="dim"/><circle cx="305" cy="75" r="70" className="dim"/><circle className="ping" cx="305" cy="75" r="48"/>
    <path className="accent" d="M278 91q7-6 7-22c0-30 40-30 40 0q0 16 7 22ZM298 99a7 7 0 0 0 14 0M305 46v-5"/>
    <path className="flow" d="M0 77h80l7-9 10 19 16-47 12 72 11-35h119M360 77h77"/>
    <g className="light"><path d="M269 73a34 34 0 0 1 12-26m48 0a34 34 0 0 1 12 26"/><circle className="red" cx="327" cy="50" r="7" fill="currentColor"/></g>
  </>,
  scenarios: <>
    <path className="dim" d="M0 75h155q20 0 20-20V31h75M175 55v62h85M300 31h36v86h-36M336 75h76"/>
    <g className="accent"><rect x="97" y="52" width="56" height="46" rx="11"/><rect x="243" y="10" width="56" height="42" rx="11"/><rect x="243" y="96" width="56" height="42" rx="11"/><circle cx="375" cy="75" r="22"/></g>
    <path d="M116 63l21 12-21 12ZM258 31h6l4-10 4 20 5-10h7m-25 86 8 7 14-16M365 75h20m-10-10v20"/>
    <path className="flow" d="M0 75h95M154 75h22V31h65M299 31h37v44h16M154 75h22v42h65M299 117h37V75h16"/>
  </>,
  event: <>
    <path d="M197 34h-17q-9 0-9 9v78q0 10 10 10h155q10 0 10-10V44q0-10-10-10h-17"/><rect className="accent" x="215" y="20" width="88" height="20" rx="6"/>
    <circle className="accent" cx="222" cy="72" r="14"/><path className="accent" d="M196 113q0-20 26-20t26 20Z"/>
    <path d="M267 67h57m-57 18h42m-42 18h29"/><circle cx="352" cy="107" r="23" fill="var(--drawing-fill)"/>
    <path className="light" d="M341 107h22m-11-11v22" strokeWidth="4"/>
    <path className="flow" d="M0 82h90l9-13 9 31 9-46 10 28h43"/>
  </>,
  clock: <>
    <circle className="accent" cx="287" cy="75" r="64"/><circle cx="287" cy="75" r="55" strokeDasharray="1 4.76"/>
    <path d="M287 33v-6m42 48h6m-48 42v6m-42-48h-6M267 54l20 21 26-15" strokeWidth="3"/>
    <path className="hand" d="M287 86V29"/><circle cx="287" cy="75" r="3" fill="currentColor"/>
    <path className="flow" d="M0 75h82l8-15 10 33 14-57 9 68 12-29h87m131 0h93"/>
    <path className="dim" d="M95 130H390M126 24h266"/>
  </>,
  file: <>
    <path d="M238 16h76l32 32v78a8 8 0 0 1-8 8H238a8 8 0 0 1-8-8V24a8 8 0 0 1 8-8Zm76 0v32h32M251 60h68m-68 17h45m-45 17h54m-54 17h31"/>
    <circle cx="349" cy="102" r="28" className="accent"/><path className="light" d="M349 118V86m-12 12 12-12 12 12" strokeWidth="4"/>
    <path className="dim" d="M12 76h188M125 44h75l30 32-30 32h-75"/>
    <path className="flow" d="M12 76h218M125 44h75l30 32-30 32h-75"/><path className="accent" d="m79 34-13 10 13 10m18-20 13 10-13 10"/>
  </>,
}

export function BannerDrawing({ name }: { name: keyof typeof drawings }) {
  return <svg className="banner-drawing" aria-hidden="true" viewBox="0 0 440 150" fill="none"
    stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
    {drawings[name]}
  </svg>
}
