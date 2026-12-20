import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { App } from './App'
import './styles.css'
import './clinical.css'

const container = document.getElementById('root')
if (!container) throw new Error('Application root is missing')

const root = createRoot(container)
root.render(
  <StrictMode>
    <App />
  </StrictMode>,
)
