import { version } from '../../package.json'
import react from '../assets/technologies/react.svg?no-inline'
import typescript from '../assets/technologies/typescript.svg?no-inline'
import kotlin from '../assets/technologies/kotlin.svg?no-inline'
import spring from '../assets/technologies/spring.svg?no-inline'
import postgres from '../assets/technologies/postgresql.svg?no-inline'
import kafka from '../assets/technologies/apachekafka.svg?no-inline'
import docker from '../assets/technologies/docker.svg?no-inline'
import aws from '../assets/technologies/amazonwebservices.svg?no-inline'
import { Icon } from './Icon'

// Devicon 2.18.0, distributed with /assets/devicon-license.txt.
const technologies = [
  ['React', react],
  ['TypeScript', typescript],
  ['Kotlin', kotlin],
  ['Spring Boot', spring],
  ['PostgreSQL', postgres],
  ['Apache Kafka (opcional)', kafka],
  ['Docker', docker],
  ['AWS', aws],
] as const

export function CoverFooter() {
  return (
    <footer className="gate-footer">
      <p className="gate-note">
        <Icon name="flask" /> Usa solo datos ficticios.
        <span className="gate-version">v{version}</span>
      </p>
      <div className="gate-tech">
        Tecnologías
        <ul aria-label="Tecnologías">
          {technologies.map(([name, src]) => (
            <li key={name}><img src={src} alt={name} title={name} width="20" height="20" /></li>
          ))}
        </ul>
      </div>
    </footer>
  )
}
