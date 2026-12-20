// Trace the blades in the original coordinate space, keeping each pivot at its petiole.
export function WindowLeaves({ texture }: { texture: string }) {
  return (
    <svg className="window-leaves" viewBox="0 0 1536 1024" aria-hidden="true">
      <defs>
        <pattern id="leaf-texture" width="1536" height="1024" patternUnits="userSpaceOnUse">
          <image href={texture} width="1536" height="1024" />
        </pattern>
      </defs>
      <g fill="url(#leaf-texture)">
        <g className="tree-tips">
          <path d="M37 64L34 50L42 49L38 40L49 37L58 40L65 54L56 64L57 82L42 81Z" />
          <path d="M50 102L69 94L80 102L77 113L68 114L78 123L73 144L60 145L51 127Z" />
        </g>
        <g className="upper-leaf">
          <path d="M75 245C44 229 108 181 143 247Q128 225 75 245Z" />
          <path d="M105 211Q129 215 142 245" stroke="#ffd58a" strokeWidth="1.2" opacity=".68" fill="none" />
        </g>
        <g className="middle-leaf">
          <path d="M114 273Q101 252 129 264C151 248 189 264 162 320Q152 301 114 273Z" />
          <path d="M141 258Q182 254 171 299" fill="none" stroke="#ffe397" opacity=".52" />
        </g>
        <g className="outer-leaf">
          <path d="M174 307L188 311C202 299 239 318 214 368Q209 345 174 318Z" />
          <path d="M187 311Q213 296 224 331" stroke="#ffdc90" opacity=".68" fill="none" />
        </g>
        <g className="lower-leaf">
          <path d="M172 386C188 368 227 390 184 450Q143 404 148 387Q151 370 172 386Z" />
          <path d="M176 383Q204 369 207 396" stroke="#ffd98f" opacity=".72" fill="none" />
        </g>
        <path className="lit-leaf" d="M204 394Q246 384 226 445Q229 424 208 415Z" />
      </g>
    </svg>
  )
}

export function Coffee() {
  return (
    <svg viewBox="0 0 1536 1024" aria-hidden="true">
      <defs>
        <linearGradient id="coffee-surface" x2="1" y2=".1">
          <stop stopColor="#754633" />
          <stop offset=".2" stopColor="#392226" />
          <stop offset=".62" stopColor="#261720" />
          <stop offset="1" stopColor="#a3562e" />
        </linearGradient>
        <linearGradient id="steam-light" x1="0" y1="1" x2="0" y2="0">
          <stop stopColor="#fff3d9" stopOpacity="0" />
          <stop offset=".15" stopColor="#ffefd5" stopOpacity=".78" />
          <stop offset=".55" stopColor="#e5edff" stopOpacity=".62" />
          <stop offset="1" stopColor="#e2ebff" stopOpacity="0" />
        </linearGradient>
      </defs>
      <g transform="translate(172.5 743) rotate(-.4)">
        <ellipse rx="45" ry="5.15" fill="url(#coffee-surface)" />
        <path d="M-44 0Q-39 -6 7 -5Q-26 -4 -36 -1Q-40 2 -28 3Q-44 2 -44 0M22 -4Q47 -3 44 1Q39 3 24 3Q49 0 22 -4" fill="#d99054" opacity=".8" />
        <path d="M12 2Q23 1 34 0M-24 -2L-13 -3" stroke="#ffc386" strokeWidth=".9" strokeLinecap="round" opacity=".72" />
      </g>
      <g className="coffee-steam" fill="none" stroke="url(#steam-light)" strokeLinecap="round">
        <path pathLength="100" strokeWidth="5" d="M161 743C178 724 140 724 160 698S172 664 155 647S146 616 164 599" />
        <path pathLength="100" strokeWidth="8" d="M181 743C161 720 205 712 181 687S164 655 186 629S174 592 171 576" />
        <path pathLength="100" strokeWidth="4" d="M194 743C212 719 177 710 195 693S219 655 202 641S177 616 195 594" />
      </g>
    </svg>
  )
}

export function MonitorLights() {
  return (
    <svg viewBox="0 0 1536 1024" aria-hidden="true" className="monitor-lights">
      <defs>
        <radialGradient id="power-glow">
          <stop stopColor="white" /><stop offset="1" stopColor="#cdeaff" stopOpacity="0" />
        </radialGradient>
        <radialGradient id="activity-glow">
          <stop stopColor="#ffd07a" /><stop offset="1" stopColor="#ff951d" stopOpacity="0" />
        </radialGradient>
      </defs>
      <g transform="translate(917 660.5)">
        <circle r="8" fill="url(#power-glow)" opacity=".65" />
        <circle r="2.4" fill="white" />
      </g>
      <g transform="translate(898.5 661.7)" className="activity-led">
        <circle r="9" fill="url(#activity-glow)" opacity=".75" />
        <circle r="2.4" fill="#ffbd4c" />
      </g>
    </svg>
  )
}

// Two identical periods let the trace cross the display without a jump at the loop boundary.
export function BedsideMonitor() {
  return (
    <svg viewBox="0 0 1536 1024" aria-hidden="true">
      <defs>
        <clipPath id="bedside-screen"><rect width="28" y="-9" height="17" /></clipPath>
        <path id="bedside-beat" d="M0 0H3Q5 -3 7 0H9L10.5 2L12 -7L14 5L15 0H17Q20 -4.5 23 0H28" />
      </defs>
      <g transform="translate(1357.3 214.2) skewY(-3.6)" clipPath="url(#bedside-screen)">
        <rect width="28" y="-9" height="17" fill="#192f50" opacity=".93" />
        <g className="pulse-trace" fill="none" stroke="#ff525c" strokeWidth="1.5" strokeLinejoin="round" strokeLinecap="round">
          <use href="#bedside-beat" />
          <use href="#bedside-beat" x="28" />
        </g>
      </g>
    </svg>
  )
}
