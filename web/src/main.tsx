import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { IdentifierForm } from './components/IdentifierForm'
import './styles.css'

const container = document.getElementById('root')
if (!container) throw new Error('Application root is missing')

const root = createRoot(container)
root.render(
  <StrictMode>
    <IdentifierForm />
  </StrictMode>,
)
