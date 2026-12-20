// Positions are measured against the 1536 × 1024 illustration, behind the window frames.
const lights = [
  [[166, 207], [204, 183], [267, 242], [401, 210], [287, 246], [330, 226], [357, 202], [427, 213]],
  [[181, 225], [249, 229], [276, 206], [292, 217], [347, 234], [382, 199], [217, 199], [406, 230]],
  [[173, 191], [198, 232], [258, 181], [283, 228], [231, 247], [352, 214], [370, 193], [414, 206]],
  [[217, 222], [194, 213], [250, 193], [287, 193], [336, 246], [366, 227], [390, 204], [437, 231]],
]

export function SantiagoNight() {
  return (
    <svg viewBox="0 0 1536 1024" aria-hidden="true" className="santiago">
      <defs>
        <clipPath id="sky-panes">
          <path d="M115 0H215L300 22V114L276 107L257 95L241 100L222 92L193 104L184 100L140 115L115 121Z
                   M325 30L440 60V140L411 128L383 118L363 125L325 121Z" />
        </clipPath>
        <linearGradient id="dusk" x2="0" y2="1">
          <stop stopColor="#343d91" /><stop offset=".58" stopColor="#aa85de" />
          <stop offset="1" stopColor="#ff96bf" />
        </linearGradient>
        <linearGradient id="storm" x2=".05" y2="1">
          <stop stopColor="#5653a0" /><stop offset=".8" stopColor="#8b63ad" />
          <stop offset="1" stopColor="#fb9aba" />
        </linearGradient>
        <radialGradient id="city-glow">
          <stop stopColor="#fff9cf" /><stop offset=".21" stopColor="#ffba79" stopOpacity=".86" />
          <stop offset="1" stopColor="#ff8f42" stopOpacity="0" />
        </radialGradient>
        <path id="cloud-bank" d="M0 32Q10 27 25 28Q36 19 53 23Q58 13 72 15Q86 -4 112 11Q120 9 128 15Q135 18 140 22Q164 17 172 26L208 30Q181 35 130 32L80 35L69 32Z" />
      </defs>
      <g clipPath="url(#sky-panes)">
        <rect x="114" width="327" height="146" fill="url(#dusk)" opacity=".44" />
        <g className="clouds-far">
          <use href="#cloud-bank" transform="translate(46 16) scale(1.2 .93)" fill="#594f9b" />
          <use href="#cloud-bank" transform="translate(265 54) scale(1.03 .67)" fill="#805aa6" />
          <use href="#cloud-bank" transform="translate(383 78) scale(.8 .72)" fill="#b173ab" />
        </g>
        <g className="clouds-near" fill="url(#storm)">
          <use href="#cloud-bank" transform="translate(63 61) scale(.77 .73)" />
          <use href="#cloud-bank" transform="translate(237 38) scale(1.05 1.04)" />
          <use href="#cloud-bank" transform="translate(362 88) scale(.62 .52)" />
        </g>
      </g>
      {lights.map((group, index) => (
        <g key={index} className="city-lights">
          {group.map(([x, y]) => (
            <g transform={`translate(${x} ${y})`} key={x}>
              <circle r="6" fill="url(#city-glow)" />
              <rect x="-1.6" y="-.9" width="3.2" height="1.8" rx=".45" fill="#ffedb9" />
            </g>
          ))}
        </g>
      ))}
      <g className="tower-light">
        <circle cx="227" cy="147" r="9" fill="url(#city-glow)" />
        <circle cx="227" cy="147" r="1.8" fill="#ff7568" />
      </g>
    </svg>
  )
}
