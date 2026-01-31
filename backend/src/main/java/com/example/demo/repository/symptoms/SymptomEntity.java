
package com.example.demo.repository.symptoms;

import com.example.demo.repository.exerciseSymptom.ExerciseSymptomEntity;
import com.example.demo.repository.patientSymptom.PatientSymptomEntity;
import com.example.demo.repository.patients.PatientEntity;
import jakarta.persistence.*;


import java.util.HashSet;
import java.util.Set;
import java.util.UUID;


@Entity
@Table(name = "symptoms")
public class SymptomEntity {

    @Id
    @GeneratedValue
    private UUID id;
    private String name;
    private String notes;

    @OneToMany(
            mappedBy = "symptom",
            cascade = CascadeType.ALL,
            orphanRemoval = true
    )
    private Set<PatientSymptomEntity> patientSymptoms;

    @OneToMany(
            mappedBy = "symptom",
            cascade = CascadeType.ALL,
            orphanRemoval = true
    )
    private Set<ExerciseSymptomEntity> exerciseSymptoms;

    public SymptomEntity() {
    }

    public SymptomEntity(UUID id, String name, String notes) {
        this.id = id;
        this.name = name;
        this.notes = notes;
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public Set<PatientSymptomEntity> getPatientSymptoms() {
        return patientSymptoms;
    }

    public void setPatientSymptoms(Set<PatientSymptomEntity> patientSymptoms) {
        this.patientSymptoms = patientSymptoms;
    }

    public Set<ExerciseSymptomEntity> getExerciseSymptoms() {
        return exerciseSymptoms;
    }

    public void setExerciseSymptoms(Set<ExerciseSymptomEntity> exerciseSymptoms) {
        this.exerciseSymptoms = exerciseSymptoms;
    }
}
