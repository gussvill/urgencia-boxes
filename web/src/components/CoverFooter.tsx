import { version } from '../../package.json'
import react from '../assets/technologies/react.svg?no-inline'
import typescript from '../assets/technologies/typescript.svg?no-inline'
import kotlin from '../assets/technologies/kotlin.svg?no-inline'
import spring from '../assets/technologies/spring.svg?no-inline'
import postgres from '../assets/technologies/postgresql.svg?no-inline'
import kafka from '../assets/technologies/apachekafka.svg?no-inline'
import docker from '../assets/technologies/docker.svg?no-inline'
import poweredByAws from '../assets/technologies/powered-by-aws-white.png?no-inline'
import { Icon } from './Icon'

// React, PostgreSQL and Kafka use Devicon 2.18.0 (/assets/devicon-license.txt).
// The remaining marks come from the projects’ official sites and brand kits.
// AWS appears only as its unaltered Powered by AWS logo for dark backgrounds, from
// aws.amazon.com/co-marketing, as the AWS Trademark Guidelines allow for content that runs on AWS.
// Name, mark, official site, and width and height as drawn. Powered by AWS keeps its exact 200 x 72 proportion.
const technologies = [
  ['React', react, 'https://react.dev/', 20, 20],
  ['TypeScript', typescript, 'https://www.typescriptlang.org/', 20, 20],
  ['Kotlin', kotlin, 'https://kotlinlang.org/', 20, 20],
  ['Spring Boot', spring, 'https://spring.io/projects/spring-boot/', 20, 20],
  ['PostgreSQL', postgres, 'https://www.postgresql.org/', 20, 20],
  ['Apache Kafka (opcional)', kafka, 'https://kafka.apache.org/', 20, 20],
  ['Docker', docker, 'https://www.docker.com/', 20, 20],
  ['Powered by AWS', poweredByAws, 'https://aws.amazon.com/', 75, 27],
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
          {technologies.map(([name, src, href, width, height]) => (
            <li key={name}>
              <a href={href} target="_blank" rel="noopener noreferrer" title={`${name} · Sitio oficial (nueva pestaña)`}>
                <img src={src} alt={name} width={width} height={height} />
                <span className="visually-hidden"> (abre en otra pestaña)</span>
              </a>
            </li>
          ))}
        </ul>
      </div>
    </footer>
  )
}
