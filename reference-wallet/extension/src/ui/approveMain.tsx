import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './styles.css'
import { ApproveApp } from './ApproveApp'

const root = document.getElementById('root')
if (root) {
  createRoot(root).render(
    <StrictMode>
      <ApproveApp />
    </StrictMode>,
  )
}
