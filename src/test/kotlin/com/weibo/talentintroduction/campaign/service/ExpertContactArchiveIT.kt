package com.weibo.talentintroduction.campaign.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.audit.repository.OperatorActionLogRepository
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.repository.ExpertEmailAliasRepository
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.service.ExpertArchiveIndex
import com.weibo.talentintroduction.expert.service.ExpertIndexService
import com.weibo.talentintroduction.mail.repository.InboundMailProcessingRepository
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withServerError
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestTemplate
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.containers.MySQLContainer

@EnabledIfSystemProperty(named = "mysqlIt", matches = "true")
@DataJdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = ["spring.flyway.placeholder-replacement=false"])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ExpertContactArchiveIT {
    companion object {
        private class Mysql : MySQLContainer<Mysql>("mysql:8.0.36")
        private val mysql = Mysql().withDatabaseName("expert_archive").withUsername("test").withPassword("test")
        @JvmStatic @BeforeAll fun start() = mysql.start()
        @JvmStatic @AfterAll fun stop() = mysql.stop()
        @JvmStatic @DynamicPropertySource fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", mysql::getJdbcUrl)
            registry.add("spring.datasource.username", mysql::getUsername)
            registry.add("spring.datasource.password", mysql::getPassword)
        }
    }

    @Autowired private lateinit var contacts: ExpertContactRepository
    @Autowired private lateinit var aliasRepository: ExpertEmailAliasRepository
    @Autowired private lateinit var inbound: InboundMailProcessingRepository
    @Autowired private lateinit var auditRepository: OperatorActionLogRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `Gurung old primary is released and the confirmed Gmail belongs to the new contact`() {
        val gmail = "gurung@example.test"
        val university = "gurung@university.example"
        jdbc.update("""INSERT INTO mail_sender_account
            (id,account_code,sender_email,sender_name,smtp_host,smtp_port,smtp_username,smtp_password,
             imap_host,imap_port,imap_username,imap_password)
            VALUES (13032,'LiLei','li@example.test','Li Lei','smtp.test',465,'test','test','imap.test',993,'test','test'),
                   (19525,'LuKai','lu@example.test','Lu Kai','smtp.test',465,'test','test','imap.test',993,'test','test')""")
        jdbc.update("INSERT INTO campaign (id,campaign_code,campaign_name,sender_account_id) VALUES (13032,'ARCHIVE-TEST','Archive test',13032)")
        jdbc.update("""INSERT INTO expert_contact
            (id,campaign_id,orcid_id,expert_email,expert_name,bound_sender_account_code)
            VALUES (13032,13032,'OLD-GURUNG',?,'Gurung','LiLei'),
                   (19525,13032,'NEW-GURUNG',?,'Gurung','LuKai')""", gmail, university)
        jdbc.update("""INSERT INTO expert_email_alias (expert_contact_id,email,normalized_email,verified)
            VALUES (19525,?,?,TRUE), (13032,'old-alias@example.test','old-alias@example.test',TRUE)""", gmail, gmail)
        jdbc.update("""INSERT INTO mail_record
            (id,expert_contact_id,direction,mail_type,sender_account_code,subject,send_status,sent_at)
            VALUES (13032,13032,'OUTBOUND','INTRODUCTION','LiLei','Original introduction','SENT',NOW())""")
        jdbc.update("""INSERT INTO mail_attachment (id,mail_record_id,file_name,storage_path)
            VALUES (13032,13032,'information.pdf','existing/information.pdf')""")
        jdbc.update("""INSERT INTO inbound_mail_processing
            (id,sender_account_code,imap_uid,from_email,received_at,process_status,process_reason,expert_contact_id)
            VALUES (19525,'LuKai',19525,?,NOW(),'MANUAL_REVIEW','TEST',19525)""", gmail)
        jdbc.update("""INSERT INTO mailbox_reply_draft
            (id,username,expert_contact_id,target_kind,inbound_processing_id,version,state,text_body,created_at,updated_at)
            VALUES (13032,'admin',13032,'OUTBOUND',0,3,'ACTIVE','Keep this draft',NOW(),NOW())""")

        val aliases = ExpertEmailAliasService(aliasRepository, contacts)
        val mapper = jacksonObjectMapper()
        val audit = OperatorActionLogService(auditRepository, mapper)
        val tx = TransactionTemplate(transactionManager)
        val primary = ExpertPrimaryEmailService(jdbc, contacts, aliasRepository, aliases, audit)
        val client = RestTemplate()
        val server = MockRestServiceServer.bindTo(client).build()
        val config = ElasticsearchProperties("http://archive-test.invalid", "test", "test", "raw", "candidate", "application")
        val index = ExpertArchiveIndex(client, config, ExpertIndexService(config, client, mapper), mapper)
        val archive = ExpertContactArchiveService(jdbc, index, mapper, audit, transactionManager)
        val guard = ExpertContactArchiveGuard(jdbc)
        val confirmation = ExpertArchiveConfirmation("OLD-GURUNG", gmail)
        val originalInbound = inbound.findById(19525L).orElseThrow()

        assertEquals(13032L, aliases.findContactByEmailOrAlias(gmail)?.id)
        assertThrows(IllegalArgumentException::class.java) {
            tx.execute { primary.change(19525, gmail, university, "admin") }
        }
        assertThrows(ResponseStatusException::class.java) {
            tx.execute { archive.archive(13032, confirmation.copy(orcidId = "NEW-GURUNG"), "admin") }
        }
        jdbc.update("""INSERT INTO mail_send_attempt (orcid_id,mail_type,account_code,message_id,status)
            VALUES ('OLD-GURUNG','INTRODUCTION','LiLei','<archive-test@test>','DELIVERY_IN_PROGRESS')""")
        assertThrows(ResponseStatusException::class.java) {
            tx.execute { archive.archive(13032, confirmation, "admin") }
        }
        jdbc.update("DELETE FROM mail_send_attempt WHERE orcid_id='OLD-GURUNG'")

        assertEquals("SNAPSHOT", tx.execute { archive.archive(13032, confirmation, "admin") }?.phase)
        assertNotNull(contacts.findById(13032L).orElseThrow().archivedAt)
        assertEquals(listOf(19525L), contacts.findFilteredContacts(null, null, null, null).map { it.id })
        assertEquals(19525L, aliases.findContactByEmailOrAlias(gmail)?.id)
        assertNull(aliases.findContactByEmailOrAlias("old-alias@example.test"))
        assertEquals(false, tx.execute { guard.lockIdentityIsActive("OLD-GURUNG") })
        assertEquals(true, tx.execute { guard.lockIdentityIsActive("NEW-GURUNG") })
        assertEquals(gmail, tx.execute { primary.change(19525, gmail, university, "admin") })
        assertEquals(19525L, aliases.findContactByEmailOrAlias(university)?.id)
        assertEquals("LuKai", contacts.findById(19525L).orElseThrow().boundSenderAccountCode)
        assertEquals(originalInbound, inbound.findById(19525L).orElseThrow())
        assertEquals("LiLei", jdbc.queryForObject("SELECT sender_account_code FROM mail_record WHERE id=13032", String::class.java))
        assertEquals("information.pdf", jdbc.queryForObject("SELECT file_name FROM mail_attachment WHERE id=13032", String::class.java))
        assertEquals(4L, jdbc.queryForObject("SELECT version FROM mailbox_reply_draft WHERE id=13032", Long::class.java))
        assertEquals("Keep this draft", jdbc.queryForObject("SELECT text_body FROM mailbox_reply_draft WHERE id=13032", String::class.java))

        val rawSearch = "${config.baseUrl}/raw/_search?allow_partial_search_results=false"
        server.expect(requestTo(rawSearch)).andRespond(withServerError())
        archive.synchronize()
        assertEquals("INDEX_SYNC_FAILED", archive.impact(13032).failureCode)
        server.verify()
        server.reset()
        tx.execute { archive.retry(13032) }

        for (layer in listOf("raw", "candidate", "application")) {
            val ownerField = if (layer == "application") ""","expertContactId":13032""" else ""
            server.expect(requestTo("${config.baseUrl}/$layer/_search?allow_partial_search_results=false"))
                .andExpect(method(HttpMethod.POST))
                .andExpect { request ->
                    val content = (request as org.springframework.mock.http.client.MockClientHttpRequest).bodyAsString
                    assertTrue(content.contains("OLD-GURUNG"))
                    assertFalse(content.contains(gmail))
                    assertFalse(content.contains("NEW-GURUNG"))
                }
                .andRespond(withSuccess("""{"_shards":{"failed":0},"hits":{"hits":[{"_id":"OLD-GURUNG",
                    "_source":{"orcidId":"OLD-GURUNG","email":"$gmail"$ownerField}}]}}""", MediaType.APPLICATION_JSON))
        }
        for (layer in listOf("raw", "candidate", "application")) {
            val doc = "${config.baseUrl}/$layer/_doc/OLD-GURUNG"
            server.expect(requestTo(doc)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""{"_seq_no":7,"_primary_term":1,"_source":{"orcidId":"OLD-GURUNG"}}""", MediaType.APPLICATION_JSON))
            server.expect(requestTo("$doc?if_seq_no=7&if_primary_term=1&refresh=wait_for"))
                .andExpect(method(HttpMethod.DELETE)).andRespond(withSuccess("""{"result":"deleted"}""", MediaType.APPLICATION_JSON))
        }
        archive.synchronize()
        assertEquals("DELETE", archive.impact(13032).phase)
        archive.synchronize()
        assertEquals("ARCHIVED", archive.impact(13032).phase)
        server.verify()

        val conflict = assertThrows(ResponseStatusException::class.java) { tx.execute { archive.restore(13032, "admin") } }
        assertEquals(HttpStatus.CONFLICT, conflict.status)
        assertEquals(19525L, aliases.findContactByEmailOrAlias(gmail)?.id)
        assertEquals("ARCHIVE_EXPERT_CONTACT", jdbc.queryForObject(
            "SELECT action_type FROM operator_action_log WHERE expert_contact_id=13032", String::class.java))

        tx.execute { primary.change(19525, university, gmail, "admin") }
        tx.execute { aliases.deleteAlias(requireNotNull(aliasRepository.findByNormalizedEmail(gmail)?.id)) }
        assertEquals("RESTORE", tx.execute { archive.restore(13032, "admin") }?.phase)
        server.reset()
        for (layer in listOf("raw", "candidate", "application")) {
            server.expect(requestTo("${config.baseUrl}/$layer/_doc/OLD-GURUNG?op_type=create&refresh=wait_for"))
                .andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess("""{"result":"created"}""", MediaType.APPLICATION_JSON))
        }
        archive.synchronize()
        assertEquals("RESTORED", archive.impact(13032).phase)
        assertNull(contacts.findById(13032L).orElseThrow().archivedAt)
        assertEquals(13032L, aliases.findContactByEmailOrAlias(gmail)?.id)
        assertEquals(13032L, aliases.findContactByEmailOrAlias("old-alias@example.test")?.id)
        assertEquals(19525L, aliases.findContactByEmailOrAlias(university)?.id)
        assertEquals(1L, jdbc.queryForObject(
            "SELECT COUNT(*) FROM operator_action_log WHERE expert_contact_id=13032 AND action_type='RESTORE_EXPERT_CONTACT'",
            Long::class.java))
        server.verify()
    }
}
