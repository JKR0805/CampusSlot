package com.campusslot.timetable;

import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class TimetableXmlParser {

    private final Schema timetableSchema;
    private final int maxPayloadBytes;

    public TimetableXmlParser(CampusSlotProperties properties) {
        this.maxPayloadBytes = properties.timetable().maxPayloadBytes();
        this.timetableSchema = loadClasspathSchema();
    }

    public record SlotDef(String roomCode, DayOfWeek day, LocalTime start, LocalTime end, String course, String faculty) {}
    public record ParsedTimetable(LocalDate semesterStart, LocalDate semesterEnd, ZoneId timezone, List<SlotDef> slots, Set<LocalDate> exclusions) {}

    public ParsedTimetable parse(byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "XML payload is empty");
        }
        if (xmlBytes.length > maxPayloadBytes) {
            throw new ApiErrorException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "XML payload exceeds maximum allowed size of " + maxPayloadBytes + " bytes"
            );
        }

        // First: XXE-hardened DOM parse (blocks DOCTYPE / entity expansion / external DTDs)
        Document doc = parseHardenedDom(xmlBytes);

        // Second: Validate against classpath XSD schema
        validateAgainstXsd(xmlBytes);

        Element root = doc.getDocumentElement();
        LocalDate semesterStart = LocalDate.parse(root.getAttribute("semesterStart"));
        LocalDate semesterEnd = LocalDate.parse(root.getAttribute("semesterEnd"));
        ZoneId zoneId;
        try {
            zoneId = ZoneId.of(root.getAttribute("timezone").trim());
        } catch (Exception e) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "Invalid timezone: " + root.getAttribute("timezone"));
        }

        List<SlotDef> slots = new ArrayList<>();
        NodeList slotNodes = root.getElementsByTagName("slot");
        for (int i = 0; i < slotNodes.getLength(); i++) {
            Element el = (Element) slotNodes.item(i);
            String room = el.getAttribute("room").trim();
            DayOfWeek day = parseDayOfWeek(el.getAttribute("day"));
            LocalTime start = LocalTime.parse(el.getAttribute("start"));
            LocalTime end = LocalTime.parse(el.getAttribute("end"));
            String course = el.getAttribute("course").trim();
            String facultyRaw = el.hasAttribute("faculty") ? el.getAttribute("faculty").trim() : "";
            String faculty = facultyRaw.isEmpty() ? null : facultyRaw;
            if (room.isEmpty() || course.isEmpty()) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "Slot room and course must be non-empty");
            }
            if (!start.isBefore(end)) {
                throw new ApiErrorException(
                        HttpStatus.BAD_REQUEST,
                        ErrorCode.INVALID_TIMETABLE_XML,
                        "Slot start time must be before end time for room " + room + " (" + course + ")"
                );
            }
            slots.add(new SlotDef(room, day, start, end, course, faculty));
        }

        Set<LocalDate> exclusions = new HashSet<>();
        NodeList exNodes = root.getElementsByTagName("exclusion");
        for (int i = 0; i < exNodes.getLength(); i++) {
            Element el = (Element) exNodes.item(i);
            exclusions.add(LocalDate.parse(el.getAttribute("date")));
        }

        return new ParsedTimetable(semesterStart, semesterEnd, zoneId, slots, exclusions);
    }

    private Document parseHardenedDom(byte[] xmlBytes) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            DocumentBuilder builder = dbf.newDocumentBuilder();
            builder.setErrorHandler(throwingErrorHandler());
            return builder.parse(new ByteArrayInputStream(xmlBytes));
        } catch (SAXParseException e) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "XML parse error at line " + e.getLineNumber() + ", column " + e.getColumnNumber() + ": " + e.getMessage()
            );
        } catch (SAXException | IOException | ParserConfigurationException e) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "Invalid XML payload: " + e.getMessage()
            );
        }
    }

    private void validateAgainstXsd(byte[] xmlBytes) {
        try {
            Validator validator = timetableSchema.newValidator();
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            validator.setErrorHandler(throwingErrorHandler());
            validator.validate(new StreamSource(new ByteArrayInputStream(xmlBytes)));
        } catch (SAXParseException e) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "XSD validation failed at line " + e.getLineNumber() + ", column " + e.getColumnNumber() + ": " + e.getMessage()
            );
        } catch (SAXException | IOException e) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "XSD validation failed: " + e.getMessage()
            );
        }
    }

    private Schema loadClasspathSchema() {
        try (InputStream is = new ClassPathResource("xsd/timetable.xsd").getInputStream()) {
            SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newSchema(new StreamSource(is));
        } catch (SAXException | IOException e) {
            throw new IllegalStateException("Failed to load classpath xsd/timetable.xsd", e);
        }
    }

    private ErrorHandler throwingErrorHandler() {
        return new ErrorHandler() {
            @Override
            public void warning(SAXParseException exception) {}
            @Override
            public void error(SAXParseException exception) throws SAXException { throw exception; }
            @Override
            public void fatalError(SAXParseException exception) throws SAXException { throw exception; }
        };
    }

    private DayOfWeek parseDayOfWeek(String code) {
        return switch (code) {
            case "MON" -> DayOfWeek.MONDAY;
            case "TUE" -> DayOfWeek.TUESDAY;
            case "WED" -> DayOfWeek.WEDNESDAY;
            case "THU" -> DayOfWeek.THURSDAY;
            case "FRI" -> DayOfWeek.FRIDAY;
            case "SAT" -> DayOfWeek.SATURDAY;
            case "SUN" -> DayOfWeek.SUNDAY;
            default -> throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "Unknown day code: " + code);
        };
    }
}
