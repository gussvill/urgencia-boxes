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

// React, PostgreSQL and Kafka use Devicon 2.18.0 (/assets/devicon-license.txt).
// The remaining marks come from the projects’ official sites and brand kits.
const technologies = [
  ['React', react, 'https://react.dev/'],
  ['TypeScript', typescript, 'https://www.typescriptlang.org/'],
  ['Kotlin', kotlin, 'https://kotlinlang.org/'],
  ['Spring Boot', spring, 'https://spring.io/projects/spring-boot/'],
  ['PostgreSQL', postgres, 'https://www.postgresql.org/'],
  ['Apache Kafka (opcional)', kafka, 'https://kafka.apache.org/'],
  ['Docker', docker, 'https://www.docker.com/'],
  ['AWS', aws, 'https://aws.amazon.com/'],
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
          {technologies.map(([name, src, href]) => (
            <li key={name}>
              <a href={href} target="_blank" rel="noopener noreferrer" title={`${name} · Sitio oficial (nueva pestaña)`}>
                <img src={src} alt={name} width="20" height="20" />
                <span className="visually-hidden"> (abre en otra pestaña)</span>
              </a>
            </li>
          ))}
        </ul>
      </div>
    </footer>
  )
}
