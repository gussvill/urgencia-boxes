import { useState } from 'react'
import room from '../assets/emergency-room.webp'
import home from '../assets/preview-home.webp'
import plan from '../assets/preview-plan.webp'
import queue from '../assets/preview-queue.webp'
import horizon from '../assets/preview-horizon.webp'
import boxes from '../assets/preview-boxes.webp'
import alerts from '../assets/preview-alerts.webp'
import activity from '../assets/preview-activity.webp'
import scenarios from '../assets/preview-scenarios.webp'
import { BedsideMonitor, Coffee, MonitorLights, WindowLeaves } from './RoomDetails'
import { SantiagoNight } from './SantiagoNight'
import './NightMotion.css'
import './ShiftScene.css'

export function ShiftScene() {
  const [paused, setPaused] = useState(false)
  return (
    <div className="shift-scene" data-paused={paused}>
      <div className="shift-art" aria-hidden="true">
        <img src={room} alt="" width="1536" height="1024" fetchPriority="high" />
        <SantiagoNight />
        <WindowLeaves texture={room} />
        <span className="art-shade" />
        <Coffee />
        <div className="monitor">
          {[home, plan, queue, horizon, boxes, alerts, activity, scenarios].map(screen => (
            <img key={screen} src={screen} alt="" width="1520" height="880" />
          ))}
        </div>
        <MonitorLights />
        <BedsideMonitor />
        <EmergencySign />
      </div>
      <button type="button" aria-label={paused ? 'Reanudar animación' : 'Pausar animación'} onClick={() => setPaused(!paused)}>
        <svg viewBox="0 0 24 24" width="20" height="20" fill="currentColor" aria-hidden="true">
          <path d={paused ? 'M7 4L20 12L7 20Z' : 'M6 5H10V19H6ZM14 5H18V19H14Z'} />
        </svg>
      </button>
    </div>
  )
}

function EmergencySign() {
  return (
    <svg viewBox="0 0 1536 1024" aria-hidden="true">
      <defs>
        <radialGradient id="beacon-halo">
          <stop stopColor="#ff9249" />
          <stop offset=".38" stopColor="#ff1b11" stopOpacity=".84" />
          <stop offset="1" stopColor="#fa1122" stopOpacity="0" />
        </radialGradient>
        <radialGradient id="beacon-flare">
          <stop stopColor="#fffedd" />
          <stop offset=".4" stopColor="#ffb568" stopOpacity=".92" />
          <stop offset="1" stopColor="#ff2718" stopOpacity="0" />
        </radialGradient>
        <linearGradient id="beacon-glass">
          <stop stopColor="#8c0812" />
          <stop offset=".5" stopColor="#ff3f27" />
          <stop offset="1" stopColor="#9b0312" />
        </linearGradient>
        <linearGradient id="sign-white" x2="0" y2="1">
          <stop stopColor="white" />
          <stop offset="1" stopColor="#d5d8d7" />
        </linearGradient>
      </defs>
      <g transform="translate(882 117) rotate(-1.6)">
        <rect x="-127" y="-32" width="254" height="65" fill="#172f52" />
        <rect x="-124" y="-24" width="202" height="50" rx="3" fill="#17212f" />
        <rect x="-124" y="-26" width="202" height="48" rx="2" fill="url(#sign-white)" />
        <path d="M-108 -16h10v9h9V3h-9v9h-10V3h-9V-7h9z" fill="#bc2921" />
        <rect x="-83" y="-21" width="155" height="38" fill="#b52b25" />
        <text x="-6" y="9" fontFamily="Arial, Helvetica, sans-serif" fontWeight="bold" fontSize="29"
          textAnchor="middle" fill="#fffdf7" letterSpacing="1.7" textLength="140" lengthAdjust="spacingAndGlyphs">URGENCIA</text>
        <g transform="translate(105 12) scale(1.18)">
          <ellipse cy="1" rx="65" ry="43" fill="url(#beacon-halo)" className="beacon-halo" />
          <path d="M-16 0L-14 -18 Q-13 -26 0 -26T14 -18L16 0Z" fill="url(#beacon-glass)" stroke="#ff8380" strokeWidth="1.25" />
          <ellipse cy="-12" rx="15" ry="12" fill="url(#beacon-flare)" className="beacon-rotor" />
          <path d="M-12 -7L-11 -17Q-11 -22 -5 -22" stroke="#ffe8dc" strokeWidth="2.4" fill="none" strokeLinecap="round" opacity=".82" />
          <rect x="-19" y="-1" width="38" height="5" rx="1.8" fill="#152236" stroke="#55647a" />
          <path d="M-17 0H17" stroke="#ffb89c" strokeWidth="1.6" />
        </g>
      </g>
    </svg>
  )
}
