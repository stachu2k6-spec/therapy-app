package com.example.demo.controllers.patients;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonSetter;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.LocalDate;
import java.util.UUID;


public class PatientDto {
    private UUID id;
    private String name;
    private String surname;
    private LocalDate birthDate;
    private String gender;
    private String address;
    private String phoneNumber;
    private String email;
    private String notes;
    private String activityLevel;
    private String photoUrl;
    public PatientDto() {
    }

    @JsonCreator(mode = JsonCreator.Mode.DISABLED)
    public PatientDto(String id, String name, String surname, LocalDate birthDate, String gender, String address, String phoneNumber, String email, String notes, String activityLevel, String photoUrl) {
        this.id = parseId(id);
        this.name = name;
        this.surname = surname;
        this.birthDate = birthDate;
        this.gender = gender;
        this.address = address;
        this.phoneNumber = phoneNumber;
        this.email = email;
        this.notes = notes;
        this.activityLevel = activityLevel;
        this.photoUrl = photoUrl;
    }

    public UUID getId() {
        return id;
    }

    @JsonSetter("id")
    @JsonDeserialize(using = IdDeserializer.class)
    public void setId(UUID id) {
        this.id = id;
    }

    private static UUID parseId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }

        UUID parsedId = UUID.fromString(id);
        if (!parsedId.toString().equalsIgnoreCase(id)) {
            throw new IllegalArgumentException("Invalid UUID format");
        }
        return parsedId;
    }

    public static final class IdDeserializer extends ValueDeserializer<UUID> {
        @Override
        public UUID deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(UUID.class, "Patient id must be a UUID string or null");
            }

            try {
                return parseId(parser.getString());
            } catch (IllegalArgumentException exception) {
                return context.reportInputMismatch(UUID.class, "Invalid UUID format for patient id");
            }
        }
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getSurname() {
        return surname;
    }

    public void setSurname(String surname) {
        this.surname = surname;
    }

    public LocalDate getBirthDate() {
        return birthDate;
    }

    public void setBirthDate(LocalDate birthDate) {
        this.birthDate = birthDate;
    }

    public String getGender() {
        return gender;
    }

    public void setGender(String gender) {
        this.gender = gender;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public String getPhoneNumber() {
        return phoneNumber;
    }

    public void setPhoneNumber(String phoneNumber) {
        this.phoneNumber = phoneNumber;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public String getActivityLevel() {
        return activityLevel;
    }

    public void setActivityLevel(String activityLevel) {
        this.activityLevel = activityLevel;
    }

    public String getPhotoUrl() {
        return photoUrl;
    }

    public void setPhotoUrl(String photoUrl) {
        this.photoUrl = photoUrl;
    }
}
